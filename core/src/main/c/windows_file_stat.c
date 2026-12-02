/* CRT-free JNI: a handle-based Windows metadata query for identity questions.
 *
 * Opens the requested path once with FILE_READ_ATTRIBUTES and FILE_FLAG_OPEN_REPARSE_POINT, then
 * answers from handle-based metadata queries. FileBasicInfo supplies the timestamps and attributes
 * used by this receipt (creation, last-access, last-write, change); BY_HANDLE_FILE_INFORMATION
 * supplies size, volume serial, and the legacy 64-bit file index; FileAttributeTagInfo supplies
 * the reparse tag when present. Java never re-opens the pathname for these identity questions, and
 * the metadata queries are not an atomic snapshot. The legacy volume+index identity pair is
 * intended for NTFS; filesystems whose 64-bit file-ID semantics are weaker, such as ReFS, are
 * outside this contract.
 *
 * Rebuild via core/src/main/c/rebuild-windows-natives.sh (needs mingw-w64 and JAVA_HOME).
 * The output must stay byte-identical on every rebuild: --no-insert-timestamp and the fixed
 * --image-base pin the PE header, and the output name must remain win_natives.dll because
 * mingw embeds it as the DLL's internal export name. CI rebuilds and compares against the
 * committed binary, so sources and DLL cannot drift apart silently.
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <jni.h>
#include "windows_jni_path.h"

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
	(void) instance;
	(void) reason;
	(void) reserved;
	return TRUE;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
	(void) vm;
	(void) reserved;
	return JNI_VERSION_1_8;
}

/* JNI encodes '_' in automodpack_core as _1. javac -h emits Java_pl_skidam_automodpack_1core_utils_cache_WindowsFileStat_read0. */
JNIEXPORT jboolean JNICALL Java_pl_skidam_automodpack_1core_utils_cache_WindowsFileStat_read0(JNIEnv *env, jclass cls, jstring jpath, jlongArray out) {
	WCHAR stack[WIN32_JNI_STACK_PATH_CHARS];
	WCHAR *wpath;
	int heap;
	HANDLE handle;
	FILE_BASIC_INFO basic;
	BY_HANDLE_FILE_INFORMATION info;
	unsigned long long file_id;
	jlong values[8];
	(void) cls;
	if (jpath == NULL || out == NULL || (*env)->GetArrayLength(env, out) < 8) return JNI_FALSE;
	if (win32_jni_path(env, jpath, stack, WIN32_JNI_STACK_PATH_CHARS, &wpath, &heap) != 0) return JNI_FALSE;
	/* OPEN_REPARSE_POINT makes a symbolic-link path open the link itself rather than its target. */
	handle = CreateFileW(wpath, FILE_READ_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL, OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, NULL);
	if (heap) HeapFree(GetProcessHeap(), 0, wpath);
	if (handle == INVALID_HANDLE_VALUE) return JNI_FALSE;
	if (!GetFileInformationByHandleEx(handle, FileBasicInfo, &basic, sizeof(basic)) || !GetFileInformationByHandle(handle, &info)) {
		CloseHandle(handle);
		return JNI_FALSE;
	}
	DWORD reparseTag = 0;
	if ((basic.FileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
		/* A reparse point is broader than a symbolic link; the reparse tag identifies the
		 * reparse mechanism (for example symbolic link, mount point, or filesystem-specific tag).
		 * A failed tag query fails the whole stat: Java must not read a reparse file as an
		 * ordinary one just because its tag was unavailable. */
		FILE_ATTRIBUTE_TAG_INFO tag;
		if (!GetFileInformationByHandleEx(handle, FileAttributeTagInfo, &tag, sizeof(tag))) {
			CloseHandle(handle);
			return JNI_FALSE;
		}
		reparseTag = tag.ReparseTag;
	}
	CloseHandle(handle);
	file_id = ((unsigned long long) info.nFileIndexHigh << 32) | (unsigned long long) info.nFileIndexLow;
	/* FileBasicInfo supplies the timestamps/attributes used by this receipt; BY_HANDLE adds size,
	 * volume serial, and legacy index; FileAttributeTagInfo supplies raw[7] for reparse points. */
	values[0] = basic.ChangeTime.QuadPart;
	values[1] = basic.LastWriteTime.QuadPart;
	values[2] = basic.CreationTime.QuadPart;
	values[3] = ((unsigned long long) info.nFileSizeHigh << 32) | (unsigned long long) info.nFileSizeLow;
	values[4] = (jlong) info.dwVolumeSerialNumber;
	values[5] = (jlong) file_id;
	values[6] = basic.FileAttributes;
	values[7] = (jlong) reparseTag;
	(*env)->SetLongArrayRegion(env, out, 0, 8, values);
	if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
	return JNI_TRUE;
}

static int is_dot_dir(const WCHAR *name, DWORD chars) {
	if (chars == 1 && name[0] == '.') return 1;
	if (chars == 2 && name[0] == '.' && name[1] == '.') return 1;
	return 0;
}

/* Bulk NTFS directory listing via FileIdBothDirectoryInfo: one directory handle open, zero per-file
 * CreateFileW opens (avoids AV minifilter IRP_MJ_CREATE per file) while still returning ChangeTime,
 * LastWriteTime, CreationTime, EndOfFile, volume serial, 64-bit FileId, and FileAttributes.
 * Returns Object[2] = { String[] names, long[] stats } (7 longs per entry), or NULL on any failure
 * so Java can fall back to Files.walkFileTree. Entries with FILE_ATTRIBUTE_REPARSE_POINT need a
 * follow-up read0() in Java for their reparse tag. */
JNIEXPORT jobjectArray JNICALL Java_pl_skidam_automodpack_1core_utils_cache_WindowsFileStat_listDirectory0(JNIEnv *env, jclass cls, jstring jpath) {
	WCHAR stack[WIN32_JNI_STACK_PATH_CHARS];
	WCHAR *wpath = NULL;
	int heap = 0;
	HANDLE handle = INVALID_HANDLE_VALUE;
	HANDLE procHeap = GetProcessHeap();
	BY_HANDLE_FILE_INFORMATION dirInfo;
	BYTE *buf = NULL;
	const DWORD bufSize = 65536;
	WCHAR *nameBuf = NULL;
	DWORD nameCap = 0;
	DWORD nameUsed = 0;
	DWORD *nameLens = NULL;
	jlong *stats = NULL;
	DWORD entryCap = 0;
	DWORD count = 0;
	jobjectArray result = NULL;
	(void) cls;

	if (jpath == NULL || procHeap == NULL) return NULL;
	if (win32_jni_path(env, jpath, stack, WIN32_JNI_STACK_PATH_CHARS, &wpath, &heap) != 0) return NULL;
	handle = CreateFileW(wpath, FILE_LIST_DIRECTORY | FILE_READ_ATTRIBUTES,
			FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL, OPEN_EXISTING,
			FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, NULL);
	if (heap) HeapFree(procHeap, 0, wpath);
	if (handle == INVALID_HANDLE_VALUE) return NULL;

	if (!GetFileInformationByHandle(handle, &dirInfo)
			|| (dirInfo.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) == 0
			|| (dirInfo.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0) {
		CloseHandle(handle);
		return NULL;
	}
	jlong volumeSerial = (jlong) dirInfo.dwVolumeSerialNumber;

	buf = (BYTE *) HeapAlloc(procHeap, 0, bufSize);
	if (buf == NULL) {
		CloseHandle(handle);
		return NULL;
	}

	int ok = 1;
	for (;;) {
		if (!GetFileInformationByHandleEx(handle, FileIdBothDirectoryInfo, buf, bufSize)) {
			DWORD err = GetLastError();
			if (err != ERROR_NO_MORE_FILES) ok = 0;
			break;
		}
		BYTE *ptr = buf;
		for (;;) {
			FILE_ID_BOTH_DIR_INFO *info = (FILE_ID_BOTH_DIR_INFO *) ptr;
			DWORD chars = info->FileNameLength / sizeof(WCHAR);
			if (chars > 0 && !is_dot_dir(info->FileName, chars)) {
				if (count == entryCap) {
					DWORD nextCap = entryCap == 0 ? 64 : entryCap * 2;
					if (nextCap < entryCap || nextCap > 0x0FFFFFFF) {
						ok = 0;
						break;
					}
					DWORD *nextLens = (DWORD *) (nameLens == NULL
							? HeapAlloc(procHeap, 0, (SIZE_T) nextCap * sizeof(DWORD))
							: HeapReAlloc(procHeap, 0, nameLens, (SIZE_T) nextCap * sizeof(DWORD)));
					if (nextLens == NULL) {
						ok = 0;
						break;
					}
					nameLens = nextLens;
					jlong *nextStats = (jlong *) (stats == NULL
							? HeapAlloc(procHeap, 0, (SIZE_T) nextCap * 7 * sizeof(jlong))
							: HeapReAlloc(procHeap, 0, stats, (SIZE_T) nextCap * 7 * sizeof(jlong)));
					if (nextStats == NULL) {
						ok = 0;
						break;
					}
					stats = nextStats;
					entryCap = nextCap;
				}
				if (nameUsed + chars > nameCap) {
					DWORD nextNameCap = nameCap == 0 ? 2048 : nameCap * 2;
					while (nextNameCap < nameUsed + chars) {
						if (nextNameCap > 0x1FFFFFFF) {
							ok = 0;
							break;
						}
						nextNameCap *= 2;
					}
					if (!ok) break;
					WCHAR *nextNames = (WCHAR *) (nameBuf == NULL
							? HeapAlloc(procHeap, 0, (SIZE_T) nextNameCap * sizeof(WCHAR))
							: HeapReAlloc(procHeap, 0, nameBuf, (SIZE_T) nextNameCap * sizeof(WCHAR)));
					if (nextNames == NULL) {
						ok = 0;
						break;
					}
					nameBuf = nextNames;
					nameCap = nextNameCap;
				}
				for (DWORD i = 0; i < chars; i++) nameBuf[nameUsed + i] = info->FileName[i];
				nameUsed += chars;
				nameLens[count] = chars;
				jlong *slot = stats + ((SIZE_T) count * 7);
				slot[0] = info->ChangeTime.QuadPart;
				slot[1] = info->LastWriteTime.QuadPart;
				slot[2] = info->CreationTime.QuadPart;
				slot[3] = info->EndOfFile.QuadPart;
				slot[4] = volumeSerial;
				slot[5] = info->FileId.QuadPart;
				slot[6] = (jlong) info->FileAttributes;
				count++;
			}
			if (info->NextEntryOffset == 0) break;
			ptr += info->NextEntryOffset;
		}
		if (!ok) break;
	}

	CloseHandle(handle);
	HeapFree(procHeap, 0, buf);

	if (ok) {
		jclass stringClass = (*env)->FindClass(env, "java/lang/String");
		jclass objectClass = (*env)->FindClass(env, "java/lang/Object");
		if (stringClass != NULL && objectClass != NULL) {
			jobjectArray jnames = (*env)->NewObjectArray(env, (jsize) count, stringClass, NULL);
			jlongArray jstats = (*env)->NewLongArray(env, (jsize) (count * 7));
			jobjectArray pair = (*env)->NewObjectArray(env, 2, objectClass, NULL);
			if (jnames != NULL && jstats != NULL && pair != NULL) {
				DWORD offset = 0;
				for (DWORD i = 0; i < count; i++) {
					jstring name = (*env)->NewString(env, (const jchar *) (nameBuf + offset), (jsize) nameLens[i]);
					offset += nameLens[i];
					if (name == NULL) {
						ok = 0;
						break;
					}
					(*env)->SetObjectArrayElement(env, jnames, (jsize) i, name);
					(*env)->DeleteLocalRef(env, name);
					if ((*env)->ExceptionCheck(env)) {
						ok = 0;
						break;
					}
				}
				if (ok) {
					if (count > 0) (*env)->SetLongArrayRegion(env, jstats, 0, (jsize) (count * 7), stats);
					if (!(*env)->ExceptionCheck(env)) {
						(*env)->SetObjectArrayElement(env, pair, 0, jnames);
						(*env)->SetObjectArrayElement(env, pair, 1, jstats);
						if (!(*env)->ExceptionCheck(env)) result = pair;
					}
				}
			}
		}
	}

	if (nameBuf != NULL) HeapFree(procHeap, 0, nameBuf);
	if (nameLens != NULL) HeapFree(procHeap, 0, nameLens);
	if (stats != NULL) HeapFree(procHeap, 0, stats);
	return result;
}
