import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;

public class WorkflowRunner {

    // ---------- settings ----------
    static final int MAX_ATTEMPTS = 3;     // 1 first try + 2 retries (this is the bound)
    static final int BASE_WAIT_MS = 200;   // wait 200 ms, then 400 ms (doubles each time)

    // ---------- shared variables ----------
    static volatile String currentInput = "";   // JSON file the mock API serves right now
    static String baseUrl = "";
    static HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static PrintWriter log;    // output/integration-log.csv  (every call)
    static PrintWriter dead;   // output/failed-events.csv    (events that were not delivered)
    static int callNo = 0;

    // memory of the mock server (the server thread changes these)
    static Set<String> processed = Collections.synchronizedSet(new HashSet<String>());           // idempotency store
    static Map<String, Integer> callCount = Collections.synchronizedMap(new HashMap<String, Integer>());    // calls per event_id
    static Map<String, Integer> storedCount = Collections.synchronizedMap(new HashMap<String, Integer>());  // times stored per event_id
    static Map<String, Integer> failBefore = Collections.synchronizedMap(new HashMap<String, Integer>());   // test setting: answer 503 before processing
    static Map<String, Integer> failAfter = Collections.synchronizedMap(new HashMap<String, Integer>());    // test setting: process, then lose the answer (503)
    static volatile int serverAccepted;   // new events stored
    static volatile int serverDupAcks;    // repeated event_id answered with 200 duplicate=true

    // counters for the scenario that is running now
    static int apiStatus, nEvents, nUnique, nDuplicates;
    static int nAssigned, nFollowUp, nEscalated, nClosed, nReview;
    static int nDelivered, nFailed, nRejected, nAttempts, nBaselineMatch;
    static Map<String, String[]> results = new HashMap<String, String[]>();   // event_id -> delivery result

    // small holder for one HTTP answer (status 0 = no answer)
    static class Reply {
        int status;
        String body = "";
    }

    // ---------- main ----------
    public static void main(String[] args) throws Exception {
        new File("output").mkdirs();
        log = new PrintWriter("output/integration-log.csv");
        log.println("scenario,call_no,method,endpoint,http_status,event_id,attempt,waited_ms,detail");
        dead = new PrintWriter("output/failed-events.csv");
        dead.println("scenario,event_id,lead_id,route_state,owner,delivery_status,delivery_attempts,last_http_status");

        HttpServer server = startServer();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        System.out.println("Mock server started at " + baseUrl + " (this computer only, no real outreach)");
        System.out.println("Retry limit: " + MAX_ATTEMPTS + " attempts per event. Idempotency key: event_id.");

        try {
            Reply health = send("setup", "GET", "/api/health", "", "", "", 0, 0);
            System.out.println("Health check: HTTP " + health.status + " " + health.body);

            // Scenario 1: normal input, nothing goes wrong
            resetServerMemory();
            runScenario("normal", "input/mock-input.json");
            void WorkflowRunner.compareWithTask3() throws Exception
            String t1 = summary() + "; matches Task 3=" + nBaselineMatch + " of " + nEvents;

            // Scenario 2: the same feed is sent again (repeated run), the server still remembers the events
            runScenario("replay", "input/mock-input.json");
            String t5 = summary();

            // Scenario 3: empty input
            resetServerMemory();
            runScenario("empty", "input/empty-input.json");
            String t2 = summary();

            // Scenario 4: synthetic events that break the rules
            resetServerMemory();
            runScenario("synthetic", "input/synthetic-test-events.json");
            String t3 = summary();

            // Scenario 5: repeated events inside one feed
            resetServerMemory();
            runScenario("duplicates", "input/synthetic-duplicate-events.json");
            String t4 = summary();

            // Scenarios 6, 7, 8: outage -> recovery -> safe re-run.
            // The webhook keeps its memory between these three scenarios.
            resetServerMemory();
            failBefore.put("EVENT-0003", 2);     // two 503 answers, then works
            failAfter.put("EVENT-0007", 1);      // stores the event, but the answer is lost once
            String[] down = {"EVENT-0004", "EVENT-0010", "EVENT-0016", "EVENT-0022"};
            for (int i = 0; i < down.length; i++) {
                failBefore.put(down[i], 999);    // the webhook is down for these events
            }
            runScenario("outage", "input/mock-input.json");
            dead.flush();
            Set<String> failedIds = readFailedIds("outage");
            String t6 = summary() + "; failed ids=" + String.join(",", failedIds)
                    + "; EVENT-0003 delivery_attempts=" + results.get("EVENT-0003")[1]
                    + "; EVENT-0007 stored " + count(storedCount, "EVENT-0007") + " time(s)";

            // The webhook is repaired: no more test failures, but its memory stays.
            // Recovery run: send only the events listed in failed-events.csv.
            failBefore.clear();
            failAfter.clear();
            runScenario("recovery", "input/mock-input.json", failedIds);
            String t7 = summary() + "; recovered exactly the failed events="
                    + (results.keySet().equals(failedIds) ? "yes" : "no")
                    + "; total stored by server=" + processed.size()
                    + "; feed events missing at server=" + countMissing("input/mock-input.json");

            // Verification run: send the whole feed again, nothing may be stored twice
            runScenario("rerun", "input/mock-input.json");
            boolean onceEach = storedCount.size() == 24;
            for (Integer c : storedCount.values()) {
                if (c != 1) {
                    onceEach = false;
                }
            }
            String t8 = summary() + "; every event stored exactly once=" + (onceEach ? "yes" : "no");

            // Direct test: the program must refuse any address that is not on this computer
            System.out.println("\n=== direct test: no real outreach guard ===");
            String savedUrl = baseUrl;
            int callsBefore = callNo;
            boolean refused = false;
            try {
                baseUrl = "http://example.com";
                send("direct-test", "GET", "/api/health", "", "", "", 0, 0);
            } catch (IllegalStateException e) {
                refused = true;
                System.out.println(e.getMessage());
            }
            baseUrl = savedUrl;
            String t9 = "non-local URL refused=" + (refused ? "yes" : "no")
                    + "; calls made=" + (callNo - callsBefore)
                    + "; local URL allowed=" + (isLocalUrl(baseUrl) ? "yes" : "no");
            System.out.println(t9);

            // ---------- validation table ----------
            PrintWriter v = new PrintWriter("output/validation-results.csv");
            v.println("test_id,test_case,expected,observed,pass_fail,evidence");

            String e1 = "API HTTP 200; events=24; unique=24; duplicates skipped=0; NEEDS_REVIEW=0; delivered=24; "
                    + "failed=0; rejected=0; attempts=24; retries=0; server accepted=24; server duplicate acks=0; "
                    + "matches Task 3=24 of 24";
            String e2 = "API HTTP 200; events=0; unique=0; duplicates skipped=0; NEEDS_REVIEW=0; delivered=0; "
                    + "failed=0; rejected=0; attempts=0; retries=0; server accepted=0; server duplicate acks=0";
            String e3 = "API HTTP 200; events=5; unique=5; duplicates skipped=0; NEEDS_REVIEW=4; delivered=4; "
                    + "failed=0; rejected=1; attempts=5; retries=0; server accepted=4; server duplicate acks=0";
            String e4 = "API HTTP 200; events=6; unique=3; duplicates skipped=3; NEEDS_REVIEW=0; delivered=3; "
                    + "failed=0; rejected=0; attempts=3; retries=0; server accepted=3; server duplicate acks=0";
            String e5 = "API HTTP 200; events=24; unique=24; duplicates skipped=0; NEEDS_REVIEW=0; delivered=24; "
                    + "failed=0; rejected=0; attempts=24; retries=0; server accepted=0; server duplicate acks=24";
            String e6 = "API HTTP 200; events=24; unique=24; duplicates skipped=0; NEEDS_REVIEW=0; delivered=20; "
                    + "failed=4; rejected=0; attempts=35; retries=11; server accepted=20; server duplicate acks=1; "
                    + "failed ids=EVENT-0004,EVENT-0010,EVENT-0016,EVENT-0022; EVENT-0003 delivery_attempts=3; "
                    + "EVENT-0007 stored 1 time(s)";
            String e7 = "API HTTP 200; events=4; unique=4; duplicates skipped=0; NEEDS_REVIEW=0; delivered=4; "
                    + "failed=0; rejected=0; attempts=4; retries=0; server accepted=4; server duplicate acks=0; "
                    + "recovered exactly the failed events=yes; total stored by server=24; "
                    + "feed events missing at server=0";
            String e8 = "API HTTP 200; events=24; unique=24; duplicates skipped=0; NEEDS_REVIEW=0; delivered=24; "
                    + "failed=0; rejected=0; attempts=24; retries=0; server accepted=0; server duplicate acks=24; "
                    + "every event stored exactly once=yes";
            String e9 = "non-local URL refused=yes; calls made=0; local URL allowed=yes";

            int passed = 0;
            passed += record(v, "T01", "Normal input", e1, t1,
                    "output/normal-routed-output.csv; output/integration-log.csv; evidence/run-log.txt");
            passed += record(v, "T02", "Missing or empty input", e2, t2,
                    "output/empty-routed-output.csv (header only); evidence/run-log.txt");
            passed += record(v, "T03", "Constraint violation", e3, t3,
                    "output/synthetic-routed-output.csv; output/failed-events.csv; evidence/run-log.txt");
            passed += record(v, "T04", "Repeated events in one feed", e4, t4,
                    "output/duplicates-routed-output.csv; evidence/run-log.txt");
            passed += record(v, "T05", "Repeated run of the same feed", e5, t5,
                    "output/replay-routed-output.csv; output/integration-log.csv; evidence/run-log.txt");
            passed += record(v, "T06", "Outage: bounded retries and failure list", e6, t6,
                    "output/outage-routed-output.csv; output/failed-events.csv; output/integration-log.csv");
            passed += record(v, "T07", "Recovery of the failed events only", e7, t7,
                    "output/recovery-routed-output.csv; output/integration-log.csv; evidence/run-log.txt");
            passed += record(v, "T08", "Re-run after recovery is safe", e8, t8,
                    "output/rerun-routed-output.csv; output/integration-log.csv; evidence/run-log.txt");
            passed += record(v, "T09", "No real outreach (local-only guard)", e9, t9,
                    "evidence/run-log.txt (direct test); output/integration-log.csv has no row for the refused call");
            v.close();

            System.out.println("\nValidation: " + passed + " of 9 cases passed (see output/validation-results.csv)");
        } finally {
            log.close();
            dead.close();
            server.stop(0);
        }
    }

    // ---------- one scenario: API -> dedupe -> route -> webhook with retries ----------
    static void runScenario(String name, String inputFile) throws Exception {
        runScenario(name, inputFile, null);
    }

    // only = null: process the whole feed. Otherwise process only these event_ids (recovery run)
    static void runScenario(String name, String inputFile, Set<String> only) throws Exception {
        resetCounters();
        currentInput = inputFile;

        System.out.println("\n=== scenario: " + name + " (" + inputFile + ") ===");
        PrintWriter out = new PrintWriter("output/" + name + "-routed-output.csv");
        out.println("event_id,lead_id,segment,status,attempt,route_state,owner,reason,"
                + "delivery_status,delivery_attempts,http_codes,delivery_note");

        // Step 1: ask the mock API for the events
        Reply res = send(name, "GET", "/api/events", "", "", "", 0, 0);
        apiStatus = res.status;
        System.out.println("GET /api/events -> HTTP " + apiStatus);
        String body = res.body.trim();

        if (apiStatus != 200 || !body.startsWith("[") || !body.endsWith("]")) {
            System.out.println("API did not return a JSON list. Nothing to route.");
            out.close();
            return;
        }

        String[] events = splitObjects(body);
        if (only != null) {
            // recovery run: keep only the events listed in failed-events.csv
            List<String> keep = new ArrayList<String>();
            for (int i = 0; i < events.length; i++) {
                if (only.contains(getValue(events[i], "event_id"))) {
                    keep.add(events[i]);
                }
            }
            events = keep.toArray(new String[0]);
            System.out.println("Recovery run: " + events.length + " event(s) selected from failed-events.csv");
        }
        nEvents = events.length;
        if (nEvents == 0) {
            System.out.println("No events received. Nothing to route and no webhook calls.");
            out.close();
            return;
        }

        // seen = event_ids already handled in this run (client side deduplication)
        Map<String, String> seen = new HashMap<String, String>();

        for (int i = 0; i < events.length; i++) {
            String[] f = {
                getValue(events[i], "event_id"),
                getValue(events[i], "lead_id"),
                getValue(events[i], "segment"),
                getValue(events[i], "status"),
                getValue(events[i], "attempt")
            };

            // Step 2: deduplication. First event_id wins, later copies are skipped.
            if (!f[0].equals("")) {
                String content = f[1] + "|" + f[2] + "|" + f[3] + "|" + f[4];
                if (seen.containsKey(f[0])) {
                    nDuplicates++;
                    String note = "same content";
                    if (!seen.get(f[0]).equals(content)) {
                        note = "different content; first one kept";
                    }
                    out.println(f[0] + "," + f[1] + "," + f[2] + "," + f[3] + "," + f[4]
                            + ",NOT_ROUTED,None,duplicate of an earlier event_id,DUPLICATE_SKIPPED,0,none," + note);
                    System.out.println(f[0] + " -> duplicate skipped (" + note + ")");
                    continue;
                }
                seen.put(f[0], content);
            }
            nUnique++;

            // Step 3: route (Task 1 rules), Step 4: send to the webhook with retries
            String[] r = route(f);   // r[0]=state, r[1]=owner, r[2]=reason
            String[] d = deliver(name, f, r);   // d[0]=status, d[1]=attempts, d[2]=http codes, d[3]=note
            results.put(f[0], d);

            out.println(f[0] + "," + f[1] + "," + f[2] + "," + f[3] + "," + f[4] + ","
                    + r[0] + "," + r[1] + "," + r[2] + "," + d[0] + "," + d[1] + "," + d[2] + "," + d[3]);
            String shownId = f[0];
            if (shownId.equals("")) {
                shownId = "(no event_id)";
            }
            System.out.println(shownId + " -> " + r[0] + " (" + r[1] + ")  " + d[0]
                    + " after " + d[1] + " attempt(s), HTTP " + d[2]);
        }
        out.close();
        System.out.println("Route states: ASSIGNED=" + nAssigned + " FOLLOW_UP=" + nFollowUp
                + " ESCALATED=" + nEscalated + " CLOSED=" + nClosed + " NEEDS_REVIEW=" + nReview);
        System.out.println(summary());
    }

    // ---------- send one result to the webhook, with bounded retries ----------
    static String[] deliver(String scenario, String[] f, String[] r) throws InterruptedException {
        String payload = "{\"event_id\":\"" + f[0] + "\",\"lead_id\":\"" + f[1]
                + "\",\"state\":\"" + r[0] + "\",\"owner\":\"" + r[1]
                + "\",\"reason\":\"" + r[2] + "\"}";

        String status = "FAILED_AFTER_RETRIES";
        String note = "";
        String codes = "";
        int attempt = 0;
        int lastCode = 0;
        int waited = 0;

        while (attempt < MAX_ATTEMPTS) {
            attempt++;
            nAttempts++;
            // the event_id is the idempotency key (sent as a header)
            Reply rep = send(scenario, "POST", "/webhook/lead-routed", payload, f[0], f[0], attempt, waited);
            lastCode = rep.status;
            if (codes.equals("")) {
                codes = "" + rep.status;
            } else {
                codes = codes + "/" + rep.status;
            }

            if (rep.status == 200) {                      // success
                status = "DELIVERED";
                nDelivered++;
                note = "ok";
                if (getValue(rep.body, "duplicate").equals("true")) {
                    note = "server confirmed duplicate";
                }
                break;
            }
            if (rep.status >= 400 && rep.status < 500) {  // our mistake: retrying will not help
                status = "REJECTED_NO_RETRY";
                nRejected++;
                note = "HTTP " + rep.status + ": " + getValue(rep.body, "error");
                break;
            }
            // 5xx or no answer = temporary problem, so try again (if attempts are left)
            if (attempt < MAX_ATTEMPTS) {
                waited = BASE_WAIT_MS * (1 << (attempt - 1));   // 200, 400, ...
                Thread.sleep(waited);
            } else {
                nFailed++;
                note = "retry limit reached";
            }
        }

        if (!status.equals("DELIVERED")) {
            dead.println(scenario + "," + f[0] + "," + f[1] + "," + r[0] + "," + r[1] + ","
                    + status + "," + attempt + "," + lastCode);
        }
        return new String[] {status, "" + attempt, codes, note};
    }

    // ---------- routing rules (same as Task 1, 2 and 3) ----------
    static String[] route(String[] f) {
        String problem = validate(f);
        if (!problem.equals("")) {
            nReview++;
            return new String[] {"NEEDS_REVIEW", "Operations Reviewer", problem};
        } else if (f[3].equals("closed")) {
            nClosed++;
            return new String[] {"CLOSED", "No owner", "status is closed"};
        } else if (f[4].equals("3")) {
            nEscalated++;
            return new String[] {"ESCALATED", getTeam(f[2]) + " Team Lead", "not closed and attempt is 3"};
        } else if (f[3].equals("open")) {
            nAssigned++;
            return new String[] {"ASSIGNED", getTeam(f[2]) + " Sales Team", "status is open and attempt below 3"};
        } else {
            nFollowUp++;
            return new String[] {"FOLLOW_UP", getTeam(f[2]) + " Sales Team", "status is pending and attempt below 3"};
        }
    }

    // Returns "" if the event is valid, otherwise returns the problem
    static String validate(String[] f) {
        String[] names = {"event_id", "lead_id", "segment", "status", "attempt"};
        for (int i = 0; i < 5; i++) {
            if (f[i].trim().equals("")) {
                return names[i] + " is missing";
            }
        }
        if (getTeam(f[2]).equals("")) {
            return "unknown segment";
        }
        if (!f[3].equals("open") && !f[3].equals("pending") && !f[3].equals("closed")) {
            return "unknown status";
        }
        if (!f[4].equals("1") && !f[4].equals("2") && !f[4].equals("3")) {
            return "attempt must be 1 to 3";
        }
        return "";
    }

    // Segment name to team name
    static String getTeam(String segment) {
        switch (segment) {
            case "Enterprise":
                return "Enterprise";
            case "Mid-market":
                return "Mid-market";
            case "Small business":
                return "SMB";
            default:
                return "";
        }
    }

    // ---------- mock server (the "other side") ----------
    static HttpServer startServer() throws IOException {
        // 127.0.0.1 = this computer only, port 0 = pick any free port
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/health", ex -> handleHealth(ex));
        server.createContext("/api/events", ex -> handleEvents(ex));
        server.createContext("/webhook/lead-routed", ex -> handleWebhook(ex));
        server.start();
        return server;
    }

    // GET /api/health
    static void handleHealth(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("GET")) {
            reply(ex, 405, "{\"error\":\"use GET\"}");
            return;
        }
        reply(ex, 200, "{\"status\":\"ok\"}");
    }

    // GET /api/events : returns the JSON file as the response body
    static void handleEvents(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("GET")) {
            reply(ex, 405, "{\"error\":\"use GET\"}");
            return;
        }
        if (!new File(currentInput).exists()) {
            reply(ex, 500, "{\"error\":\"input file not found\"}");
            return;
        }
        reply(ex, 200, Files.readString(Paths.get(currentInput)));
    }

    // POST /webhook/lead-routed : checks the payload, remembers event_ids (idempotency)
    static void handleWebhook(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("POST")) {
            reply(ex, 405, "{\"error\":\"use POST\"}");
            return;
        }
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        if (key == null) {
            key = "";
        }

        // 1. check the payload (400 = the sender made a mistake)
        String[] required = {"event_id", "lead_id", "state", "owner", "reason"};
        for (int i = 0; i < required.length; i++) {
            if (getValue(body, required[i]).equals("")) {
                reply(ex, 400, "{\"error\":\"" + required[i] + " is missing\"}");
                return;
            }
        }
        String state = getValue(body, "state");
        if (!state.equals("ASSIGNED") && !state.equals("FOLLOW_UP") && !state.equals("ESCALATED")
                && !state.equals("CLOSED") && !state.equals("NEEDS_REVIEW")) {
            reply(ex, 400, "{\"error\":\"state is not allowed\"}");
            return;
        }
        String eventId = getValue(body, "event_id");
        if (key.equals("")) {
            reply(ex, 400, "{\"error\":\"Idempotency-Key header is missing\"}");
            return;
        }
        if (!key.equals(eventId)) {
            reply(ex, 400, "{\"error\":\"Idempotency-Key must equal event_id\"}");
            return;
        }
        callCount.put(eventId, count(callCount, eventId) + 1);

        // 2. test setting: pretend the service is down (nothing is stored)
        int fb = count(failBefore, eventId);
        if (fb > 0) {
            failBefore.put(eventId, fb - 1);
            reply(ex, 503, "{\"error\":\"service unavailable\"}");
            return;
        }

        // 3. idempotency: has this event_id been stored before?
        boolean duplicate = processed.contains(key);
        if (duplicate) {
            serverDupAcks++;
        } else {
            processed.add(key);
            storedCount.put(eventId, count(storedCount, eventId) + 1);
            serverAccepted++;
        }

        // 4. test setting: the event is stored, but the answer is lost
        int fa = count(failAfter, eventId);
        if (!duplicate && fa > 0) {
            failAfter.put(eventId, fa - 1);
            reply(ex, 503, "{\"error\":\"answer lost\"}");
            return;
        }

        reply(ex, 200, "{\"received\":true,\"duplicate\":" + duplicate + ",\"event_id\":\"" + eventId + "\"}");
    }

    // Sends the response back
    static void reply(HttpExchange ex, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        OutputStream os = ex.getResponseBody();
        os.write(bytes);
        os.close();
    }

    // Value from a map, 0 if the key is not there
    static int count(Map<String, Integer> m, String key) {
        Integer v = m.get(key);
        if (v == null) {
            return 0;
        }
        return v;
    }

    // Clears the memory of the mock server (a fresh server for the next scenario)
    static void resetServerMemory() {
        processed.clear();
        callCount.clear();
        storedCount.clear();
        failBefore.clear();
        failAfter.clear();
    }

    // ---------- client helper (calls the mock server and logs the call) ----------
    static Reply send(String scenario, String method, String path, String body, String eventId,
                      String key, int attempt, int waitedMs) throws InterruptedException {
        // safety guard: only addresses on this computer are allowed (no real outreach)
        if (!isLocalUrl(baseUrl + path)) {
            throw new IllegalStateException("Refusing to call a non-local address: " + baseUrl);
        }
        Reply rep = new Reply();
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(5));
            if (method.equals("POST")) {
                b.header("Content-Type", "application/json");
                if (!key.equals("")) {
                    b.header("Idempotency-Key", key);
                }
                b.POST(HttpRequest.BodyPublishers.ofString(body));
            } else {
                b.GET();
            }
            HttpResponse<String> res = client.send(b.build(), HttpResponse.BodyHandlers.ofString());
            rep.status = res.statusCode();
            rep.body = res.body();
        } catch (IOException e) {
            rep.status = 0;   // no answer (timeout or connection problem)
        }

        callNo++;
        String detail = "ok";
        if (rep.status == 0) {
            detail = "no answer";
        } else if (rep.status != 200) {
            detail = getValue(rep.body, "error");
            if (detail.equals("")) {
                detail = "error";
            }
        } else if (getValue(rep.body, "duplicate").equals("true")) {
            detail = "duplicate acknowledged";
        }
        log.println(scenario + "," + callNo + "," + method + "," + path + "," + rep.status + ","
                + eventId + "," + attempt + "," + waitedMs + "," + detail);
        return rep;
    }

    // true only for http://127.0.0.1 or http://localhost (this computer)
    static boolean isLocalUrl(String url) {
        try {
            String host = URI.create(url).getHost();
            return "127.0.0.1".equals(host) || "localhost".equals(host);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // event_ids that ended as FAILED_AFTER_RETRIES in one scenario (read from output/failed-events.csv)
    static Set<String> readFailedIds(String scenario) throws Exception {
        Set<String> ids = new LinkedHashSet<String>();
        Scanner sc = new Scanner(new File("output/failed-events.csv"));
        sc.nextLine();   // skip header
        while (sc.hasNextLine()) {
            String[] p = sc.nextLine().split(",", -1);
            if (p[0].equals(scenario) && p[5].equals("FAILED_AFTER_RETRIES") && !p[1].equals("")) {
                ids.add(p[1]);
            }
        }
        sc.close();
        return ids;
    }

    // How many events of a feed file are NOT stored by the webhook
    static int countMissing(String file) throws Exception {
        String[] events = splitObjects(Files.readString(Paths.get(file)).trim());
        int missing = 0;
        for (int i = 0; i < events.length; i++) {
            if (!processed.contains(getValue(events[i], "event_id"))) {
                missing++;
            }
        }
        return missing;
    }

    // ---------- small JSON helpers (flat objects only) ----------
    // Cuts "[ {..}, {..} ]" into one text per object
    static String[] splitObjects(String json) {
        String body = json.trim();
        body = body.substring(1, body.length() - 1).trim();   // remove [ and ]
        if (body.equals("")) {
            return new String[0];
        }
        String[] parts = body.split("\\}");
        for (int i = 0; i < parts.length; i++) {
            parts[i] = parts[i].trim();
            if (parts[i].startsWith(",")) {
                parts[i] = parts[i].substring(1).trim();
            }
        }
        return parts;
    }

    // Finds "key": value inside one object. Missing key or null gives ""
    static String getValue(String obj, String key) {
        int k = obj.indexOf("\"" + key + "\"");
        if (k == -1) {
            return "";
        }
        int colon = obj.indexOf(":", k);
        if (colon == -1) {
            return "";
        }
        String rest = obj.substring(colon + 1).trim();
        String value;
        if (rest.startsWith("\"")) {
            int end = rest.indexOf("\"", 1);
            if (end == -1) {
                return "";
            }
            value = rest.substring(1, end);
        } else {
            int end = rest.indexOf(",");
            if (end == -1) {
                end = rest.length();
            }
            value = rest.substring(0, end).replace("}", "").trim();
        }
        if (value.equals("null")) {
            return "";
        }
        return value.trim();
    }

    // ---------- checks and reports ----------
    static void resetCounters() {
        apiStatus = 0; nEvents = 0; nUnique = 0; nDuplicates = 0;
        nAssigned = 0; nFollowUp = 0; nEscalated = 0; nClosed = 0; nReview = 0;
        nDelivered = 0; nFailed = 0; nRejected = 0; nAttempts = 0; nBaselineMatch = 0;
        serverAccepted = 0; serverDupAcks = 0;
        results.clear();
    }

    static String summary() {
        return "API HTTP " + apiStatus + "; events=" + nEvents + "; unique=" + nUnique
                + "; duplicates skipped=" + nDuplicates + "; NEEDS_REVIEW=" + nReview
                + "; delivered=" + nDelivered + "; failed=" + nFailed + "; rejected=" + nRejected
                + "; attempts=" + nAttempts + "; retries=" + (nAttempts - nUnique)
                + "; server accepted=" + serverAccepted + "; server duplicate acks=" + serverDupAcks;
    }

    // First n columns of a CSV line
    static String firstColumns(String line, int n) {
        String[] p = line.split(",", -1);
        String s = "";
        for (int i = 0; i < n && i < p.length; i++) {
            if (i > 0) {
                s = s + ",";
            }
            s = s + p[i];
        }
        return s;
    }

    // Compares output/normal-routed-output.csv with the Task 3 result (first 8 columns)
    static void compareWithTask3() throws Exception {
        Scanner a = new Scanner(new File("input/task3-normal-routed-output.csv"));
        Scanner b = new Scanner(new File("output/normal-routed-output.csv"));
        a.nextLine();   // skip header
        b.nextLine();
        nBaselineMatch = 0;
        while (a.hasNextLine() && b.hasNextLine()) {
            if (firstColumns(a.nextLine(), 8).equals(firstColumns(b.nextLine(), 8))) {
                nBaselineMatch++;
            }
        }
        a.close();
        b.close();
        System.out.println("Task 3 comparison: " + nBaselineMatch + " of " + nEvents + " rows are identical");
    }

    // Writes one row of the validation table. Returns 1 for PASS, 0 for FAIL
    static int record(PrintWriter v, String id, String testCase, String expected, String observed, String evidence) {
        boolean pass = expected.equals(observed);
        String result = pass ? "PASS" : "FAIL";
        v.println(id + "," + testCase + "," + expected + "," + observed + "," + result + "," + evidence);
        System.out.println(id + " " + testCase + ": " + result);
        if (!pass) {
            System.out.println("   expected: " + expected);
            System.out.println("   observed: " + observed);
        }
        return pass ? 1 : 0;
    }
}
