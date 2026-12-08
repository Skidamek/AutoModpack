---------------------------- MODULE StagedProjection ----------------------------
\* Model of StagedProjection: client/active/, active.next/, active.prev/ and the completion marker.
\* Each action is one filesystem step. A crash can strike between any two steps (including inside
\* recovery), a held live tree can refuse the flip, and the second rename can fail. Deleting a tree
\* is not atomic, so a crash mid-delete leaves a "half" tree; renaming a directory is atomic.
\* Run: tlc -config StagedProjection.cfg StagedProjection.tla

VARIABLES active, next, prev, marker, pc

vars == <<active, next, prev, marker, pc>>
Trees == {"old", "new"}
Dir == Trees \cup {"half", "none"}

TypeOK ==
    /\ active \in Dir /\ next \in Dir /\ prev \in Dir
    /\ marker \in {"none", "new"}
    /\ pc \in {"idle", "failed", "s_dropMarker", "s_discardNext", "s_prev", "s_build", "s_complete", "s_mark",
               "f_check", "f_discardPrev", "f_moveActive", "f_moveNext", "f_restore", "f_dropMarker", "f_discardPrev2",
               "r_check", "r_discardNext", "r_tail", "r_discardPrev"}

Init == active = "old" /\ next = "none" /\ prev = "none" /\ marker = "none" /\ pc = "idle"

\* One step of a non-atomic delete: a whole tree becomes half, a half tree becomes none.
Shrink(d) == IF d = "half" THEN "none" ELSE "half"

\* ---- stage(): build active.next/ beside the live tree, mark it complete, then flip ----
StartStage == pc = "idle" /\ pc' = "s_dropMarker" /\ UNCHANGED <<active, next, prev, marker>>
DropMarker == pc = "s_dropMarker" /\ marker' = "none" /\ pc' = "s_discardNext" /\ UNCHANGED <<active, next, prev>>
DiscardStaleNext == pc = "s_discardNext" /\
    IF next = "none" THEN pc' = "s_prev" /\ UNCHANGED <<active, next, prev, marker>>
    ELSE next' = Shrink(next) /\ UNCHANGED <<active, prev, marker, pc>>
SettlePrev == pc = "s_prev" /\
    IF prev = "none" THEN pc' = "s_build" /\ UNCHANGED <<active, next, prev, marker>>
    ELSE IF active # "none" THEN prev' = Shrink(prev) /\ UNCHANGED <<active, next, marker, pc>>
    ELSE active' = prev /\ prev' = "none" /\ pc' = "s_build" /\ UNCHANGED <<next, marker>>
Build == pc = "s_build" /\ next' = "half" /\ pc' = "s_complete" /\ UNCHANGED <<active, prev, marker>>
Complete == pc = "s_complete" /\ next' = "new" /\ pc' = "s_mark" /\ UNCHANGED <<active, prev, marker>>
Mark == pc = "s_mark" /\ marker' = "new" /\ pc' = "f_check" /\ UNCHANGED <<active, next, prev>>

\* ---- flip(): shared by stage() and recover() ----
FlipCheck == pc = "f_check" /\
    IF active = "none" THEN pc' = "f_moveNext" /\ UNCHANGED <<active, next, prev, marker>>
    \* A held live tree leaves the complete stage for the next boot, or the flip goes ahead.
    ELSE \/ pc' = "idle" /\ UNCHANGED <<active, next, prev, marker>>
         \/ pc' = "f_discardPrev" /\ UNCHANGED <<active, next, prev, marker>>
FlipDiscardPrev == pc = "f_discardPrev" /\
    IF prev = "none" THEN pc' = "f_moveActive" /\ UNCHANGED <<active, next, prev, marker>>
    ELSE prev' = Shrink(prev) /\ UNCHANGED <<active, next, marker, pc>>
MoveActive == pc = "f_moveActive" /\ prev' = active /\ active' = "none" /\ pc' = "f_moveNext" /\ UNCHANGED <<next, marker>>
MoveNext == pc = "f_moveNext" /\
    \/ active' = next /\ next' = "none" /\ pc' = "f_dropMarker" /\ UNCHANGED <<prev, marker>>
    \/ pc' = "f_restore" /\ UNCHANGED <<active, next, prev, marker>>  \* the second rename fails
Restore == pc = "f_restore" /\
    \/ /\ IF active = "none" /\ prev # "none" THEN active' = prev /\ prev' = "none" ELSE UNCHANGED <<active, prev>>
       /\ pc' = "failed" /\ UNCHANGED <<next, marker>>
    \/ pc' = "failed" /\ UNCHANGED <<active, next, prev, marker>>  \* the restore rename fails too
FlipDropMarker == pc = "f_dropMarker" /\ marker' = "none" /\ pc' = "f_discardPrev2" /\ UNCHANGED <<active, next, prev>>
FlipDiscardPrev2 == pc = "f_discardPrev2" /\
    IF prev = "none" THEN pc' = "idle" /\ UNCHANGED <<active, next, prev, marker>>
    ELSE \/ prev' = Shrink(prev) /\ UNCHANGED <<active, next, marker, pc>>
         \/ pc' = "idle" /\ UNCHANGED <<active, next, prev, marker>>  \* a held old tree is left for the next boot

\* ---- recover(): the boot gate, run after a crash or a failed apply ----
Boot == pc # "r_check" /\ pc' = "r_check" /\ UNCHANGED <<active, next, prev, marker>>
RecoverCheck == pc = "r_check" /\
    IF next # "none" /\ marker = "none" THEN pc' = "r_discardNext" /\ UNCHANGED <<active, next, prev, marker>>
    ELSE IF next # "none" THEN pc' = "f_check" /\ UNCHANGED <<active, next, prev, marker>>
    ELSE pc' = "r_tail" /\ UNCHANGED <<active, next, prev, marker>>
RecoverDiscardNext == pc = "r_discardNext" /\
    IF next = "none" THEN marker' = "none" /\ pc' = "r_tail" /\ UNCHANGED <<active, next, prev>>
    ELSE next' = Shrink(next) /\ UNCHANGED <<active, prev, marker, pc>>
RecoverTail == pc = "r_tail" /\ marker' = "none" /\
    IF active = "none" /\ prev # "none" THEN active' = prev /\ prev' = "none" /\ pc' = "idle" /\ UNCHANGED next
    ELSE IF active # "none" /\ prev # "none" THEN pc' = "r_discardPrev" /\ UNCHANGED <<active, next, prev>>
    ELSE pc' = "idle" /\ UNCHANGED <<active, next, prev>>
RecoverDiscardPrev == pc = "r_discardPrev" /\
    IF prev = "none" THEN pc' = "idle" /\ UNCHANGED <<active, next, prev, marker>>
    ELSE prev' = Shrink(prev) /\ UNCHANGED <<active, next, marker, pc>>

Next ==
    \/ StartStage \/ DropMarker \/ DiscardStaleNext \/ SettlePrev \/ Build \/ Complete \/ Mark
    \/ FlipCheck \/ FlipDiscardPrev \/ MoveActive \/ MoveNext \/ Restore \/ FlipDropMarker \/ FlipDiscardPrev2
    \/ Boot \/ RecoverCheck \/ RecoverDiscardNext \/ RecoverTail \/ RecoverDiscardPrev

Spec == Init /\ [][Next]_vars

\* ---- invariants ----
\* The loader never sees half a tree: only a complete tree is ever renamed into active/.
NeverHalfLive == active # "half"
\* A marker only ever sits beside a complete stage, or beside nothing once the stage moved into active/.
MarkerMeansComplete == marker = "new" => next \in {"new", "none"}
\* A complete tree always survives somewhere, so a crash at any step can be undone.
SomeTreeSurvives == active \in Trees \/ prev \in Trees \/ (next = "new" /\ marker = "new")
\* Whenever an apply or a boot gate settles, a complete tree is live.
SettledIsLive == pc = "idle" => active \in Trees
=================================================================================
