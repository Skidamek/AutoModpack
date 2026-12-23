# Contributing

Bug fixes, documentation improvements, and translations are welcome. If you plan a large change, open an issue first so we can agree on the approach before you write code.

## Pull requests

Keep each pull request focused on one change. Describe the problem, your fix, and how you tested it.

Before you open a pull request, run these commands:

```bash
./gradlew formatApply
./gradlew formatCheck
./gradlew :core:test
./gradlew build
```

## Code formatting

Gradle is the formatting authority:

- `./gradlew formatApply` formats Java, Gradle Kotlin, and text files.
- `./gradlew formatCheck` checks formatting and the Checkstyle rules without modifying files. Checkstyle catches what the formatter cannot fix: star imports, multi-line bodies without braces, empty catch blocks without a comment, case conversion without a locale, and nested ternaries.

The style uses tabs at four columns, a 120-column limit for Java, and a 160-column limit for Kotlin. Stonecutter templates get tab and whitespace normalization only so version directives stay intact. Generated files under `versions/` are never formatted.

IntelliJ IDEA reads `.editorconfig` automatically. Run `./gradlew formatApply` before committing so the result matches CI.

## Documentation

User documentation lives in `docs/` as `.mdx` files published to the ModdedMC Wiki. Write in plain English and make sure every claim matches the current code.

## Bug reports

Search existing issues before opening a new one. Include your Minecraft version, modloader, AutoModpack version, relevant logs, and steps to reproduce the problem.

## Translations

Locale files live in `src/main/resources/assets/automodpack/lang/`.

1. Check if a file for your language already exists. Minecraft locale codes are listed on the [Minecraft Wiki](https://minecraft.wiki/w/Language#Languages).
2. If your language does not exist, copy `en_us.json` to `<locale_code>.json` (for example `it_it.json`).
3. Translate the values and keep the exact same number of `%s` placeholders as English.

Every locale must keep the same regular keys as `en_us.json`. Counted strings follow the plural rules below.

### Plural strings

Counted text (file counts, group counts, conflict counts) uses `UiFormat.plural(count, "automodpack.foo.bar")`. Java picks a CLDR plural category for the active language and looks up `automodpack.foo.bar.<category>`, falling back to `.other` when that category is missing.

| Suffix | When it is selected (examples) |
| --- | --- |
| `.one` | Singular: English `1`; Polish `1`; Russian `1, 21, 31…` (not `11`); French `0` and `1` |
| `.few` | Slavic 2 to 4 except teens: Polish, Silesian, Russian, Ukrainian `2, 3, 4, 22…` |
| `.many` | Remaining Slavic counts: `0, 5, 11 to 14, 25…` |
| `.other` | Everything else, and the required fallback for every plural family |

English ships `.one` and `.other`. Languages without cardinal agreement (`zh_cn`, `zh_tw`, `ko_kr`) only need `.other`. Polish, Silesian, Russian, and Ukrainian ship `.one`, `.few`, `.many`, and `.other` together:

```json
"automodpack.browser.summary.one": "%s plik, %s",
"automodpack.browser.summary.few": "%s pliki, %s",
"automodpack.browser.summary.many": "%s plików, %s",
"automodpack.browser.summary.other": "%s plików, %s"
```

Keep sibling keys of one family next to each other in the JSON file.

Not every `.other` key is a plural fallback. For example, `automodpack.browser.content.other` is the content kind named "Other". Only bases passed to `UiFormat.plural(...)` (`automodpack.browser.conflicts`, `automodpack.browser.customSummary`, `automodpack.browser.effectsSummary`, `automodpack.browser.folderSummary`, `automodpack.browser.summary`, `automodpack.clientSettings.pinnedMods.count`, `automodpack.confirm.fileCount`, `automodpack.confirm.keepExistingMods`, `automodpack.confirm.moveExistingMods`, `automodpack.confirm.unverifiedCount`, `automodpack.firstConnect.existingModsKeep`, `automodpack.repair.broken`, `automodpack.repair.keepConfigs`, `automodpack.repair.keepSettings`, `automodpack.selection.cascadeTurnedOff`, `automodpack.selection.conflictTurnedOff`, `automodpack.selection.metrics`, `automodpack.storage.cleanupForgets`, `automodpack.storage.forgetsInstances`, `automodpack.stateHistory.configs`, `automodpack.stateHistory.forgetWarning`, `automodpack.stateHistory.mods`, `automodpack.stateHistory.modsAdded`, `automodpack.stateHistory.modsRemoved`, `automodpack.stateHistory.modsUpdated`, `automodpack.stateHistory.otherFiles`, `automodpack.stateHistory.youAdded`, `automodpack.stateHistory.youChanged`, `automodpack.stateHistory.youRemoved`, `automodpack.stateHistory.youUpdated`, `automodpack.update.groupsSelected`, `automodpack.update.newGroups`, `automodpack.update.unverifiedTrusted`) take extra `.one`, `.few`, or `.many` keys, and every locale must ship their `.other` key.

When adding a new language with non-English plural rules, add a `case` to `PluralCategory` (`core/src/main/java/pl/skidam/automodpack_core/utils/PluralCategory.java`) following [CLDR cardinal rules](https://unicode.org/reports/tr35/tr35-numbers.html#Language_Plural_Rules). Languages without agreement (`zh`, `ja`, `ko`, `th`, `vi`) already map to `other`.

When adding a new counted string in Java, call `UiFormat.plural(count, "automodpack.your.key", extraArgs…)` (the count is always the first `%s`), add `.other` to every locale file, and add `.one`, `.few`, and `.many` where the language needs them.

Verify plural rules with:

```bash
./gradlew :core:test --tests "*PluralCategoryTest"
```
