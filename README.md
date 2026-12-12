# Task 4: Test and Document Workflow (Simulated Lead Routing)

Fictional practice case. No real clients, accounts, credentials or personal data.
Everything runs on this computer only (127.0.0.1). **No real outreach**: the program sends no e-mail, SMS or
calls, and it refuses any address that is not on this computer.

![Workflow map](workflow-map.png)

## 1. What this task does
Tasks 1 to 3 built the lead routing workflow with a mock API, a mock webhook, retries and deduplication.
Task 4 tests the two risky situations end to end and documents how to operate the workflow:
1. **Repeated events:** the same event_id inside one feed, and the same feed sent twice.
2. **Failure recovery:** the webhook is down for some events, they are listed, repaired and re-sent,
   and nothing is stored twice.
3. **Runbook:** [RUNBOOK.md](RUNBOOK.md) explains running, reading results, incident playbooks, recovery
   and verification for an operator.

## 2. Files
| File | Purpose |
|---|---|
| **RUNBOOK.md** | The runbook (main deliverable) |
| workflow-map.png / .dot | Original-to-output workflow including recovery, and its source |
| WorkflowRunner.java | Mock server, client, routing rules, recovery run and self-checks |
| input/mock-input.json | Supplied sample events (24). Same data as practice-data.csv, unchanged |
| input/practice-data.csv | Original practice input, unchanged |
| input/data-dictionary.csv | Original field descriptions, unchanged |
| input/validation-template.csv | Original blank template, unchanged |
| input/task3-normal-routed-output.csv | Task 3 result, used as the baseline to compare against |
| input/empty-input.json | SYNTHETIC input: an empty list (T02) |
| input/synthetic-test-events.json | SYNTHETIC input: 5 events that break the rules (T03) |
| input/synthetic-duplicate-events.json | SYNTHETIC input: 6 events with repeated event_ids (T04) |
| output/normal-routed-output.csv | Normal run, 24 events |
| output/replay-routed-output.csv | Same feed sent a second time (T05) |
| output/empty-routed-output.csv | Empty input, header only |
| output/synthetic-routed-output.csv | Rule-breaking synthetic events |
| output/duplicates-routed-output.csv | Feed with repeated event_ids |
| output/outage-routed-output.csv | Run during a webhook outage (T06) |
| output/recovery-routed-output.csv | Recovery run: only the failed events (T07) |
| output/rerun-routed-output.csv | Whole feed again after recovery (T08) |
| output/failed-events.csv | Events that were not delivered |
| output/integration-log.csv | Every call: endpoint, HTTP status, event_id, attempt number, wait time |
| output/validation-results.csv | Filled validation template (T01 to T09) |
| evidence/run-log.txt | Console output of the run |
| evidence/run-screenshot-*.png | Screenshots of the run on my laptop |

## 3. Assumptions and decisions
- Field names, allowed values and routing rules are unchanged from Tasks 1 to 3. The normal run matches
  the Task 3 result for 24 of 24 rows.
- Retry rules from Task 3 are kept: 3 attempts in total, waits of 200 ms and 400 ms, only HTTP 503 or no
  answer is retried, HTTP 400 is not retried.
- Recovery only re-sends events that ended as FAILED_AFTER_RETRIES. Events rejected with HTTP 400 are data
  problems and need a corrected source record, so they are not re-sent.
- Re-sending is safe because event_id is the idempotency key: the webhook stores an event_id once and
  answers `duplicate=true` for later copies.
- **Test setup for the outage:** the mock webhook is told to fail for six events. EVENT-0004, EVENT-0010,
  EVENT-0016 and EVENT-0022 always answer 503. EVENT-0003 answers 503 twice and then works. EVENT-0007
  stores the event but the answer is lost once. Before the recovery run these failure settings are removed
  (the webhook is "repaired"), but its memory of stored event_ids stays.
- **No real outreach:** the client checks the address before every call and only allows 127.0.0.1 and
  localhost. Test T09 tries a non-local address and proves that it is refused and that no call is made.

## 4. Original-to-output workflow
input/mock-input.json -> local-only guard -> run (mock API, skip repeated ids, route, POST with
Idempotency-Key, up to 3 attempts) -> DELIVERED / REJECTED_NO_RETRY / FAILED_AFTER_RETRIES ->
output/failed-events.csv -> repair the webhook -> recovery run for the failed ids only ->
verification run of the whole feed -> output files

Changes from the original input: the original values are not changed. The output adds route_state, owner,
reason, delivery_status, delivery_attempts, http_codes and delivery_note columns.

## 5. Tools, steps and run
Tools:
- Java (run tested with JDK 21; needs JDK 11 or later). No extra libraries.
- Graphviz, to draw the workflow map from workflow-map.dot
- JSON and CSV files for input, output and test records
- AI assistant (Claude)

Steps:
1. Read the Task 4 brief and checked that mock-input.json, practice-data.csv and the data dictionary are
   the same as in Task 3.
2. Took the Task 3 program and its result as the baseline.
3. Added the local-only guard, the recovery run (re-send only the ids from failed-events.csv) and a
   check that every event is stored exactly once.
4. Created the outage test setup and kept the three synthetic inputs from Task 3.
5. Ran the program. It compares expected and observed results and writes output/validation-results.csv.
6. Broke the code on purpose in a scratch copy five times (guard switched off, recovery sending the whole
   feed, idempotency check off, retry limit 4, deduplication off) and confirmed that the matching tests
   FAIL. The checks can therefore detect errors.
7. Wrote the runbook from the behaviour seen in the run.

Setup and run (open this folder as the working directory):

    javac WorkflowRunner.java
    java WorkflowRunner

In VS Code: File > Open Folder > select this folder, open WorkflowRunner.java, click Run.
Each run rewrites the files in output/. The run takes about 9 seconds because of the waiting times.
The port number in the first line changes on every run.

## 6. Results
| Scenario | Events | Delivered | Failed | Attempts | Stored new | Duplicate answers |
|---|---|---|---|---|---|---|
| normal | 24 | 24 | 0 | 24 | 24 | 0 |
| replay (same feed again) | 24 | 24 | 0 | 24 | 0 | 24 |
| duplicates in one feed | 6 (3 skipped) | 3 | 0 | 3 | 3 | 0 |
| outage | 24 | 20 | 4 | 35 | 20 | 1 |
| recovery (failed ids only) | 4 | 4 | 0 | 4 | 4 | 0 |
| rerun (whole feed again) | 24 | 24 | 0 | 24 | 0 | 24 |

After outage and recovery the webhook holds all 24 events, each exactly once, and none is missing.

## 7. Validation
| Test | Case | Expected | Observed | Result |
|---|---|---|---|---|
| T01 | Normal input | 24 delivered, 0 retries, same as Task 3 | same | PASS |
| T02 | Empty input | 0 events, 0 calls, no crash | same | PASS |
| T03 | Constraint violation (5 synthetic events) | 4 NEEDS_REVIEW; the event without event_id is rejected (400) and not retried | same | PASS |
| T04 | Repeated events in one feed | 6 in, 3 unique, 3 skipped | same | PASS |
| T05 | Repeated run of the same feed | 0 stored new, 24 duplicate answers | same | PASS |
| T06 | Outage | 20 delivered, 4 failed after 3 attempts and listed, 35 attempts, 11 retries | same | PASS |
| T07 | Recovery of the failed events only | exactly the 4 failed events sent, all delivered, 24 stored in total, 0 missing | same | PASS |
| T08 | Re-run after recovery | 0 stored new, 24 duplicate answers, every event stored exactly once | same | PASS |
| T09 | No real outreach | non-local address refused, 0 calls made | same | PASS |

9 of 9 cases passed. Full text and evidence file names are in output/validation-results.csv.

## 8. Limitations
- The webhook keeps the event_ids only in memory. When the program ends they are lost, so the recovery
  steps are demonstrated inside one program run. A real system needs a database or cache with an expiry time.
- The recovery run is started by the test program, not by a command-line switch. The runbook describes the
  procedure an operator would follow.
- Fixed waiting times without random jitter.
- A repeated event_id with changed content is skipped (first copy wins). A real change needs a new event_id.
- The JSON reader only supports flat objects. Values with quotes, commas or braces are not supported.
- Server and client run in the same program, so this simulates an integration; it is not two separate systems.
- Values are case-sensitive ("Open" goes to NEEDS_REVIEW).

## 9. Assistance
Prepared with help from an AI assistant (Claude).
