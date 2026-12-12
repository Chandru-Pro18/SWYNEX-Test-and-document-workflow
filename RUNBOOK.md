# Runbook: Lead Routing Workflow (simulated project)

Fictional practice case. All events are synthetic. Nothing in this workflow contacts a real person or system.

## 1. Purpose and scope
This runbook tells an operator how to run the lead routing workflow, how to read its results, and what to do
when something goes wrong. The workflow reads lead events from a mock API, routes each lead to an owner,
and sends the result to a mock webhook. It covers: normal runs, repeated events, webhook outages,
recovery of failed events, rejected data, and empty feeds.

## 2. Safety rules: no real outreach
- The "owner" in the results (for example "Enterprise Sales Team") is only a text label. The program does
  not send e-mail, SMS, calls or CRM updates. No such code exists in it.
- The client refuses any address that is not 127.0.0.1 or localhost. If it is asked to call another
  address it stops with `Refusing to call a non-local address` before any network call is made.
  This is tested in T09.
- Use only the synthetic input files in `input/`. Do not put real customer data, passwords or API keys
  into any file.

## 3. Quick reference
| Item | Value |
|---|---|
| Program | `WorkflowRunner.java` (Java 11 or later, no extra libraries) |
| Compile | `javac WorkflowRunner.java` |
| Run | `java WorkflowRunner` (run time about 9 seconds because of retry waits) |
| VS Code | File > Open Folder > this folder, open `WorkflowRunner.java`, click Run |
| Feed | `input/mock-input.json` (24 events) |
| Retry limit | 3 attempts per event, waits 200 ms then 400 ms |
| Idempotency key | `event_id`, sent as header `Idempotency-Key` |
| Where failures are listed | `output/failed-events.csv` |
| Where every call is logged | `output/integration-log.csv` |
| Where test results are | `output/validation-results.csv` |

## 4. Before you start
1. `java -version` shows 11 or later.
2. The folder that contains `input/` is open as the VS Code folder (File > Open Folder). If only a single
   file is open, the program fails with `FileNotFoundException: input\mock-input.json`.
3. No other program needs a fixed port. The mock server picks a free port by itself.

## 5. Normal run
1. Run the program.
2. The first lines show `Mock server started at http://127.0.0.1:<port>` and the retry limit.
3. A good run ends with `Validation: 9 of 9 cases passed`.
4. In the `normal` scenario you should see: 24 events, delivered=24, failed=0, attempts=24, retries=0,
   `Task 3 comparison: 24 of 24 rows are identical`.
   Route states: ASSIGNED 5, FOLLOW_UP 5, ESCALATED 5, CLOSED 9, NEEDS_REVIEW 0.

## 6. How to read the results
**route_state** (decided by the routing rules, first match wins)
| State | Meaning | Owner |
|---|---|---|
| NEEDS_REVIEW | A field is missing or has a value that is not allowed | Operations Reviewer |
| CLOSED | status is closed | No owner |
| ESCALATED | not closed and attempt is 3 | Team Lead of the segment |
| ASSIGNED | status is open and attempt below 3 | Sales Team of the segment |
| FOLLOW_UP | status is pending and attempt below 3 | Sales Team of the segment |

**delivery_status** (what happened when the result was sent to the webhook)
| Status | Meaning | Operator action |
|---|---|---|
| DELIVERED | HTTP 200. The webhook stored the event, or confirmed it already had it (`server confirmed duplicate`) | none |
| FAILED_AFTER_RETRIES | HTTP 503 or no answer on all 3 attempts | Playbook A and B |
| REJECTED_NO_RETRY | HTTP 400. The data is wrong, retrying cannot help | Playbook E |
| DUPLICATE_SKIPPED | The event_id was already seen earlier in the same feed. Not routed, not sent | Playbook C |

**HTTP codes in the log:** 200 = accepted or confirmed duplicate; 400 = invalid payload or missing
Idempotency-Key; 404 = unknown address; 405 = wrong method; 503 = webhook temporarily unavailable;
0 = no answer.

## 7. Playbooks

### A. Some events show FAILED_AFTER_RETRIES (webhook outage)
- **Symptom:** console shows `FAILED_AFTER_RETRIES after 3 attempt(s), HTTP 503/503/503`; the event is listed
  in `output/failed-events.csv`; the summary line shows `failed=` above 0.
- **What the system already did:** it tried 3 times with waits of 200 ms and 400 ms, then stopped and moved
  on to the next event. Nothing was sent more than 3 times.
- **Do not:** edit the output files by hand or send the events again with a new event_id.
- **Action:** find the cause (the webhook was unavailable), wait until it is repaired, then follow Playbook B.
- **Example in the tests:** scenario `outage`: EVENT-0004, EVENT-0010, EVENT-0016 and EVENT-0022 failed;
  20 events were delivered. EVENT-0003 (503 twice, then 200) and EVENT-0007 (answer lost once) recovered
  by themselves through retries.

### B. Recover the failed events
1. Confirm the webhook is working again (the health check at the start of the run shows `HTTP 200`).
2. Open `output/failed-events.csv`. Take the rows with delivery_status `FAILED_AFTER_RETRIES`.
   Rows with `REJECTED_NO_RETRY` are data problems, they are not part of recovery (Playbook E).
3. Run the recovery: process the feed again, but only for the event_ids from step 2.
   (In the test program this is the scenario `recovery`, which reads the list from `failed-events.csv`.)
4. Check: all selected events show DELIVERED, `server accepted` equals the number of recovered events,
   `server duplicate acks=0`.
5. Verify (section 8).
- **If you are not sure which events failed:** running the whole feed again is also safe. Events that were
  stored before are answered with `duplicate=true` and are not stored again (scenario `rerun`, test T08).
- **Example in the tests:** scenario `recovery` sent exactly the 4 failed events, all DELIVERED on the
  first attempt; the webhook then held all 24 events.

### C. Repeated events inside one feed
- **Symptom:** `duplicate skipped (same content)` or `duplicate skipped (different content; first one kept)`.
- **Meaning:** the same event_id appears more than once. Only the first copy is routed and sent.
- **Action:** none for "same content". For "different content" check with the source system, because the
  later change was not applied. A real change must come with a new event_id.
- **Example:** `input/synthetic-duplicate-events.json`, test T04: 6 events in, 3 sent, 3 skipped.

### D. The same feed is run twice
- **Symptom:** `server accepted=0; server duplicate acks=24` and delivery_note `server confirmed duplicate`.
- **Meaning:** the webhook remembered every event_id and stored nothing twice. This is expected and safe.
- **Action:** none. Example: scenarios `replay` and `rerun`, tests T05 and T08.

### E. Events show REJECTED_NO_RETRY (HTTP 400)
- **Symptom:** `HTTP 400: <field> is missing` (for example `event_id is missing`); the row is in `failed-events.csv`.
- **Meaning:** the data is invalid. Without an event_id there is no idempotency key, so the webhook refuses it.
- **Action:** correct the data in the source system and send the corrected event. Do not retry the same payload.
- **Example:** the last row of `input/synthetic-test-events.json`, test T03.

### F. Events show NEEDS_REVIEW
- **Meaning:** the event has a missing field, an unknown segment or status, or attempt outside 1 to 3. It is
  still sent to the webhook with owner `Operations Reviewer`, and the `reason` column says what is wrong.
- **Action:** the Operations Reviewer corrects the source data. No values are filled in automatically.

### G. The feed is empty
- **Symptom:** `No events received. Nothing to route and no webhook calls.`
- **Action:** check that the source really had no events. The program ends normally. Test T02.

### H. The program does not start
| Symptom | Likely cause | Fix |
|---|---|---|
| `FileNotFoundException: input\mock-input.json` | Wrong folder is open | File > Open Folder, choose the folder that contains `input/` |
| `javac` or `java` not found | JDK not installed or not on PATH | Install JDK 11 or later and reopen VS Code |
| `Refusing to call a non-local address` | Base address was changed to something other than 127.0.0.1 | Change it back, this guard is intended |
| Any test shows FAIL | A rule or setting was changed | Read the `expected` and `observed` lines under the FAIL, undo the change |

## 8. Verification after a recovery
- [ ] `output/failed-events.csv` has no row with `FAILED_AFTER_RETRIES` for the recovery run.
- [ ] Recovery run: `delivered` equals the number of recovered events, `failed=0`.
- [ ] Verification run of the whole feed: `server accepted=0`, `server duplicate acks=24`.
- [ ] Every event stored exactly once; no feed event is missing at the webhook (T07 and T08 print this).
- [ ] `output/validation-results.csv`: all rows PASS.

## 9. When to stop and escalate
- The recovery run shows FAILED_AFTER_RETRIES again for the same events: the webhook is still not repaired.
  Stop, do not repeat in a loop, and report to the owner of the webhook.
- A test shows FAIL: stop, keep the run log and report it before using any result.
- Any address other than 127.0.0.1 appears anywhere: stop immediately.

## 10. Which test proves which procedure
| Procedure | Test |
|---|---|
| Normal run | T01 |
| Empty feed (G) | T02 |
| Rejected or invalid data (E, F) | T03 |
| Repeated events in a feed (C) | T04 |
| Same feed twice (D) | T05, T08 |
| Outage, bounded retries, failure list (A) | T06 |
| Recovery of failed events (B) | T07 |
| No real outreach (section 2) | T09 |

## 11. How this runbook maps to the program
`WorkflowRunner.java` is a test harness that plays all scenarios one after another against a mock server in
the same program. The "operator repairs the webhook" step is simulated by switching off the injected test
failures. The recovery run reads `output/failed-events.csv`, exactly as an operator procedure would.
The webhook remembers event_ids only while the program runs (see limitations in README.md).
