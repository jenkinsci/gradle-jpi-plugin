-------------------------- MODULE LaunchLifecycle --------------------------
EXTENDS Naturals, Sequences

CONSTANTS MaxAttempts, CleanupReadFailure, WaitForExit
VARIABLES phase, attempt, processAlive, readerAlive, directory, stopRequested,
          event, events, marker

vars == <<phase, attempt, processAlive, readerAlive, directory, stopRequested,
          event, events, marker>>
ReadEvents == {"success", "crash", "exit", "readError"}
Events == ReadEvents \cup {"timeout", "interrupt", "launchError"}

\* One task owns one attempt at a time; Gradle's build-service scheduler is outside this model.
\* The preserve-work-directory debugging option is disabled in this model.
\* A stop request includes forced termination, stream closure and reader cancellation.
\* The launcher joins a process group/job before the nested build may fork.
\* Gradle native detachment is disabled so its single-use daemon stays in that boundary.
\* Other descendants do not explicitly detach from the inherited process group.
\* processAlive tracks every member of the boundary, including reparented processes.
\* Exit acknowledgements assume termination and reader cancellation eventually succeed;
\* Java retains the directory and fails when its bounded shutdown cannot establish that.
Init == /\ phase = "ready" /\ attempt = 0
        /\ processAlive = FALSE /\ readerAlive = FALSE /\ directory = FALSE
        /\ stopRequested = FALSE /\ event = "none" /\ events = <<>> /\ marker = FALSE

Start == /\ phase = "ready"
         /\ phase' = "launching" /\ attempt' = attempt + 1 /\ directory' = TRUE
         /\ stopRequested' = FALSE /\ event' = "none"
         /\ UNCHANGED <<processAlive, readerAlive, events, marker>>

Launch == /\ phase = "launching" /\ phase' = "waiting"
          /\ processAlive' = TRUE /\ readerAlive' = TRUE
          /\ UNCHANGED <<attempt, directory, stopRequested, event, events, marker>>

LaunchError == /\ phase = "launching" /\ phase' = "cleanup"
               /\ event' = "launchError" /\ events' = Append(events, "launchError")
               /\ UNCHANGED <<attempt, processAlive, readerAlive, directory, stopRequested, marker>>

Read == /\ phase = "waiting"
        /\ \E outcome \in ReadEvents:
             /\ event' = outcome /\ events' = Append(events, outcome)
        /\ readerAlive' = FALSE /\ phase' = "stopping"
        /\ UNCHANGED <<attempt, processAlive, directory, stopRequested, marker>>

\* The first output or timeout wins; cancellation can still fail a launch during shutdown.
Cancel == /\ phase = "waiting"
          /\ \E outcome \in {"timeout", "interrupt"}:
               /\ event' = outcome /\ events' = Append(events, outcome)
          /\ phase' = "stopping"
          /\ UNCHANGED <<attempt, processAlive, readerAlive, directory, stopRequested, marker>>

CancelDuringShutdown == /\ phase \in {"stopping", "awaiting", "cleanup", "decide"}
                        /\ event \notin {"interrupt", "readError", "launchError", "exit"}
                        /\ event' = "interrupt"
                        /\ events' = [events EXCEPT ![Len(events)] = "interrupt"]
                        /\ UNCHANGED <<phase, attempt, processAlive, readerAlive, directory, stopRequested, marker>>

Stop == /\ phase = "stopping"
        /\ UNCHANGED processAlive
        /\ IF event = "readError" /\ ~CleanupReadFailure
              THEN /\ phase' = "cleanup" /\ stopRequested' = FALSE
              ELSE /\ phase' = "awaiting" /\ stopRequested' = TRUE
        /\ UNCHANGED <<attempt, readerAlive, directory, event, events, marker>>

ProcessExit == /\ phase = "awaiting" /\ stopRequested /\ processAlive
               /\ processAlive' = FALSE
               /\ UNCHANGED <<phase, attempt, readerAlive, directory, stopRequested, event, events, marker>>
ReaderExit == /\ phase = "awaiting" /\ stopRequested /\ readerAlive
              /\ readerAlive' = FALSE
              /\ UNCHANGED <<phase, attempt, processAlive, directory, stopRequested, event, events, marker>>
AwaitExit == /\ phase = "awaiting"
             /\ (~WaitForExit \/ (~processAlive /\ ~readerAlive))
             /\ phase' = "cleanup"
             /\ UNCHANGED <<attempt, processAlive, readerAlive, directory, stopRequested, event, events, marker>>
Cleanup == /\ phase = "cleanup" /\ phase' = "decide" /\ directory' = FALSE
           /\ UNCHANGED <<attempt, processAlive, readerAlive, stopRequested, event, events, marker>>
Decide == /\ phase = "decide"
          /\ IF event = "timeout" /\ attempt < MaxAttempts
                THEN /\ phase' = "ready" /\ marker' = FALSE
                ELSE /\ phase' = "done" /\ marker' = (event = "success")
          /\ UNCHANGED <<attempt, processAlive, readerAlive, directory, stopRequested, event, events>>
Done == /\ phase = "done" /\ UNCHANGED vars
Next == Start \/ Launch \/ LaunchError \/ Read \/ Cancel \/ Stop \/ ProcessExit
        \/ CancelDuringShutdown \/ ReaderExit \/ AwaitExit \/ Cleanup \/ Decide \/ Done
Spec == Init /\ [][Next]_vars /\ WF_vars(Next)

BindingTypeOK == /\ phase \in {"ready", "launching", "waiting", "stopping", "awaiting", "cleanup", "decide", "done"}
                 /\ attempt \in Nat /\ events \in Seq(STRING)
                 /\ directory \in BOOLEAN /\ marker \in BOOLEAN
TypeOK == /\ BindingTypeOK
          /\ attempt \in 0..MaxAttempts /\ event \in Events \cup {"none"}
          /\ events \in Seq(Events) /\ Len(events) <= MaxAttempts
          /\ processAlive \in BOOLEAN /\ readerAlive \in BOOLEAN
          /\ stopRequested \in BOOLEAN
CleanupSafe == phase \in {"cleanup", "decide", "done"} => ~processAlive /\ ~readerAlive
RetrySafe == (phase = "ready" /\ attempt > 0) =>
                 event = "timeout" /\ ~directory /\ ~processAlive /\ ~readerAlive
MarkerSafe == marker => phase = "done" /\ event = "success" /\ ~directory
EarlyExitStopsProcesses == phase = "done" /\ event = "exit" => ~directory /\ ~processAlive /\ ~marker
EventuallyDone == <>(phase = "done")
ExitObservationPreserved == [](event = "exit" => [](event = "exit"))
LaunchFailurePreserved == [](event = "launchError" => [](event = "launchError"))
=============================================================================
