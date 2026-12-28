package io.jenkins.plugins.instabox;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import net.sf.json.JSONObject;
import org.junit.Test;

public class InstaboxClientTest {
    private static final String ID = "m_00000000000000000000000000";
    private static final String OTHER_ID = "m_11111111111111111111111111";
    private static final String TOKEN_ID = "cn_00000000000000000000000000";
    private static final String ENDPOINT = "https://provider.invalid";
    private static final String CREDENTIAL = "synthetic-api-credential";

    @Test
    public void createUsesDurableIdentityAndDisablesPersonalSecretDelivery() throws Exception {
        RecordingClient transport = new RecordingClient();
        transport.reply(
                202, "{\"machineId\":\"" + ID + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        String creationRequest = InstaboxClient.createRequest("fixture-agent", "universal", 4, 8192, 15, 600);
        InstaboxClient.Machine machine = client(transport).create("fixture-agent", creationRequest, "fixture-identity");
        assertEquals(ID, machine.id());
        assertEquals("creating", machine.state());
        assertFalse(machine.ready());
        HttpRequest request = transport.requests.getFirst();
        assertEquals("POST", request.method());
        assertEquals(ENDPOINT + "/v1/machines", request.uri().toString());
        assertEquals(CREDENTIAL, request.headers().firstValue("X-API-Key").orElseThrow());
        assertEquals(
                "fixture-identity",
                request.headers().firstValue("Idempotency-Key").orElseThrow());
        JSONObject body = JSONObject.fromObject(readBody(request));
        assertEquals("universal", body.getString("templateId"));
        assertEquals(4, body.getInt("vcpus"));
        assertEquals(8192, body.getInt("memMiB"));
        assertFalse(body.containsKey("persistentDiskGiB"));
        assertFalse(body.containsKey("autoSuspendAfterSeconds"));
        assertFalse(body.containsKey("maxRunMinutes"));
        assertFalse(body.getBoolean("vault"));
        assertTrue(body.getJSONArray("secrets").isEmpty());
        assertTrue(body.getJSONArray("envSecrets").isEmpty());
        assertEquals(2400, body.getInt("deleteAfterSeconds"));
        assertFalse(body.containsKey("diskGiB"));
        assertEquals("op_00000000000000000000000000", machine.creationOperationId());
        for (String state : List.of("queued", "running", "succeeded")) {
            transport.reply(
                    200,
                    "{\"id\":\"" + machine.creationOperationId() + "\",\"machineId\":\"" + ID
                            + "\",\"type\":\"create\",\"state\":\"" + state + "\"}");
        }
        client(transport).awaitCreation(machine.creationOperationId(), ID, System.currentTimeMillis() + 30_000);
        assertEquals(4, transport.requests.size());
        assertTrue(transport.requests.subList(1, 4).stream()
                .allMatch(value -> value.method().equals("GET")
                        && value.uri().getRawQuery().equals("wait=25s")));
    }

    @Test
    public void creationOperationRejectsWrongIdentityAndIncompleteState() {
        String operationId = "op_00000000000000000000000000";
        String valid = "{\"id\":\"" + operationId + "\",\"machineId\":\"" + ID
                + "\",\"type\":\"create\",\"state\":\"succeeded\"}";
        for (String invalid : List.of(
                "{}",
                valid.replace(ID, OTHER_ID),
                valid.replace("create", "delete"),
                valid.replace(operationId, "op_11111111111111111111111111"),
                valid.replace("succeeded", "failed"),
                valid.replace("succeeded", "unknown"),
                valid.replace("\"succeeded\"", "null"))) {
            var transport = new RecordingClient();
            transport.reply(200, invalid);
            assertThrows(
                    IOException.class,
                    () -> client(transport).awaitCreation(operationId, ID, System.currentTimeMillis() + 30_000));
            assertEquals(1, transport.requests.size());
        }
    }

    @Test
    public void diskResizeRequiresProviderReadBackOfTheOwnedMachine() throws Exception {
        String initial = machine(ID, "fixture-agent").replace("}}", "},\"storage\":{\"sizeGiB\":20}}");
        for (int target : List.of(100, 200)) {
            RecordingClient transport = new RecordingClient();
            transport.reply(200, initial);
            transport.reply(202, "{}");
            transport.reply(200, initial.replace(":20", ":" + target));
            client(transport).resizeDisk(ID, target);
            HttpRequest request = transport.requests.get(1);
            assertEquals(
                    List.of("GET", "PATCH", "GET"),
                    transport.requests.stream().map(HttpRequest::method).toList());
            assertEquals(ENDPOINT + "/v1/machines/" + ID, request.uri().toString());
            assertEquals(
                    "resize-" + ID + "-" + target,
                    request.headers().firstValue("Idempotency-Key").orElseThrow());
            assertEquals("{\"persistentDiskGiB\":" + target + ",\"metadata\":null}", readBody(request));
        }
        String resized = initial.replace(":20", ":100");
        for (String invalid : List.of(
                machine(ID, "fixture-agent"), resized.replace(ID, OTHER_ID), resized.replace("100", "\"100\""))) {
            var rejected = new RecordingClient();
            rejected.reply(200, invalid);
            assertThrows(IOException.class, () -> client(rejected).resizeDisk(ID, 100));
            assertEquals(1, rejected.requests.size());
        }
        var refused = new RecordingClient();
        refused.reply(200, initial);
        refused.reply(409, "{}");
        assertThrows(InstaboxClient.ApiException.class, () -> client(refused).resizeDisk(ID, 100));
        assertEquals(2, refused.requests.size());
    }

    @Test
    public void diskResizeRetryDoesNotShrinkOrRepeatCompletedGrowth() throws Exception {
        String current = machine(ID, "fixture-agent").replace("}}", "},\"storage\":{\"sizeGiB\":200}}");
        var complete = new RecordingClient();
        complete.reply(200, current);
        client(complete).resizeDisk(ID, 200);
        assertEquals(
                List.of("GET"),
                complete.requests.stream().map(HttpRequest::method).toList());
        var shrink = new RecordingClient();
        shrink.reply(200, current);
        assertThrows(IOException.class, () -> client(shrink).resizeDisk(ID, 100));
        assertEquals(
                List.of("GET"),
                shrink.requests.stream().map(HttpRequest::method).toList());
    }

    @Test
    public void snapshotCreationAppliesRequestedSizeWithoutSendingDiskOrTemplateOverrides() throws Exception {
        var configuration = InstaboxMachineConfiguration.fromMap(Map.of(
                "schemaVersion",
                1,
                "snapshotId",
                "sn_00000000000000000000000000",
                "vcpus",
                8,
                "memoryMiB",
                16384,
                "diskGiB",
                200));
        var transport = new RecordingClient();
        transport.reply(
                202, "{\"machineId\":\"" + ID + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        assertEquals(
                ID,
                client(transport)
                        .create(
                                "fixture-snapshot",
                                InstaboxClient.snapshotCreateRequest("fixture-snapshot", configuration, 60, 600),
                                "fixture-request")
                        .id());
        var request = transport.requests.getFirst();
        var body = JSONObject.fromObject(readBody(request));
        assertEquals(
                java.util.Set.of(
                        "name",
                        "snapshotId",
                        "vcpus",
                        "memMiB",
                        "deleteAfterSeconds",
                        "vault",
                        "secrets",
                        "envSecrets"),
                body.keySet());
        assertEquals("sn_00000000000000000000000000", body.getString("snapshotId"));
        assertEquals(8, body.getInt("vcpus"));
        assertEquals(16384, body.getInt("memMiB"));
        assertFalse(body.getBoolean("vault"));
        assertTrue(body.getJSONArray("secrets").isEmpty());
        assertTrue(body.getJSONArray("envSecrets").isEmpty());
        assertEquals(
                "fixture-request",
                request.headers().firstValue("Idempotency-Key").orElseThrow());
    }

    @Test
    public void providerDefaultSizeOmitsOptionalFieldsAndKeepsSecretIsolation() throws Exception {
        var transport = new RecordingClient();
        transport.reply(
                202, "{\"machineId\":\"" + ID + "\",\"id\":\"op_00000000000000000000000000\",\"type\":\"create\"}");
        String request = InstaboxClient.createRequest("fixture-agent", "ci@2026-01-01.1", 0, 0, 15, 600);
        client(transport).create("fixture-agent", request, "fixture-request");
        assertEquals(request, readBody(transport.requests.getFirst()));
        var body = JSONObject.fromObject(request);
        assertEquals(
                java.util.Set.of("name", "templateId", "deleteAfterSeconds", "vault", "secrets", "envSecrets"),
                body.keySet());
        assertEquals("ci@2026-01-01.1", body.getString("templateId"));
        assertEquals(2400, body.getInt("deleteAfterSeconds"));
        assertFalse(body.getBoolean("vault"));
        assertTrue(body.getJSONArray("secrets").isEmpty());
        assertTrue(body.getJSONArray("envSecrets").isEmpty());
        assertThrows(
                IllegalArgumentException.class,
                () -> InstaboxClient.createRequest("fixture-agent", "ci", 2, 0, 15, 600));
        assertEquals(1, transport.requests.size());
    }

    @Test
    public void listingReadsEveryPageBeforeReturningAnOwnedMachine() throws Exception {
        RecordingClient transport = new RecordingClient();
        transport.reply(200, "{\"machines\":[" + machine(ID, "fixture-agent") + "],\"nextCursor\":\"next + page\"}");
        transport.reply(200, "{\"machines\":[" + machine(OTHER_ID, "other-agent") + "],\"nextCursor\":null}");
        assertEquals(
                ID, client(transport).findByName("fixture-agent").orElseThrow().id());
        assertEquals(2, transport.requests.size());
        assertEquals(
                "limit=100&cursor=next+%2B+page",
                transport.requests.get(1).uri().getRawQuery());
    }

    @Test
    public void incompleteAmbiguousAndLoopingListingsFailClosed() {
        for (String second : List.of(
                "{\"machines\":[]}",
                "{\"machines\":[],\"nextCursor\":\"again\"}",
                "{\"machines\":[" + machine(OTHER_ID, "fixture-agent") + "],\"nextCursor\":null}",
                "{\"machines\":\"wrong-type\",\"nextCursor\":null}")) {
            RecordingClient transport = new RecordingClient();
            transport.reply(200, "{\"machines\":[" + machine(ID, "fixture-agent") + "],\"nextCursor\":\"again\"}");
            transport.reply(200, second);
            assertThrows(IOException.class, () -> client(transport).findByName("fixture-agent"));
            assertEquals(2, transport.requests.size());
        }
    }

    @Test
    public void deletionChecksOwnershipAndSendsExplicitConfirmation() throws Exception {
        RecordingClient mismatch = new RecordingClient();
        mismatch.reply(200, machine(ID, "another-owner"));
        assertThrows(IOException.class, () -> client(mismatch).ownedMachine(ID, "fixture-agent"));
        assertEquals(1, mismatch.requests.size());

        RecordingClient creating = new RecordingClient();
        creating.reply(
                200, machine(ID, "fixture-agent").replace("running", "creating").replace("true", "false"));
        assertThrows(IOException.class, () -> client(creating).ownedMachine(ID, "fixture-agent"));
        assertEquals(1, creating.requests.size());

        RecordingClient owned = new RecordingClient();
        owned.reply(200, machine(ID, "fixture-agent"));
        owned.reply(202, "{\"machineId\":\"" + ID + "\",\"id\":\"op_11111111111111111111111111\",\"type\":\"delete\"}");
        var api = client(owned);
        var machine = api.ownedMachine(ID, "fixture-agent").orElseThrow();
        assertEquals("op_11111111111111111111111111", api.requestDeletion(machine.id(), null));
        HttpRequest deletion = owned.requests.get(1);
        assertEquals("DELETE", deletion.method());
        assertEquals(ID, deletion.headers().firstValue("X-Confirm-Delete").orElseThrow());
        assertEquals(
                "delete-" + ID, deletion.headers().firstValue("Idempotency-Key").orElseThrow());

        RecordingClient absent = new RecordingClient();
        absent.reply(404, "");
        assertTrue(client(absent).ownedMachine(ID, "fixture-agent").isEmpty());
        assertEquals(1, absent.requests.size());

        for (String invalid : List.of(
                "{}",
                "{\"machineId\":\"" + ID + "\",\"type\":\"delete\"}",
                "{\"machineId\":\"" + ID + "\",\"id\":\"bad\",\"type\":\"delete\"}",
                "{\"machineId\":\"" + OTHER_ID + "\",\"id\":\"op_11111111111111111111111111\",\"type\":\"delete\"}")) {
            var transport = new RecordingClient();
            transport.reply(202, invalid);
            assertThrows(IOException.class, () -> client(transport).requestDeletion(ID, null));
            assertEquals(1, transport.requests.size());
        }
    }

    @Test
    public void deletionRequiresTheMatchedOperationAndNeverTreatsAMissAsSuccess() throws Exception {
        String operation = "op_11111111111111111111111111";
        String response = "{\"id\":\"" + operation + "\",\"machineId\":\"" + ID
                + "\",\"type\":\"delete\",\"state\":\"succeeded\"}";
        for (String invalid : List.of(
                "{}",
                response.replace(ID, OTHER_ID),
                response.replace("delete", "create"),
                response.replace(operation, "op_00000000000000000000000000"),
                response.replace("succeeded", "stopped"),
                response.replace("\"succeeded\"", "null"))) {
            var transport = new RecordingClient();
            transport.reply(200, invalid);
            assertThrows(IOException.class, () -> client(transport).deletionState(operation, ID));
            assertEquals(1, transport.requests.size());
        }
        var transport = new RecordingClient();
        var api = client(transport);
        transport.reply(404, "");
        assertThrows(InstaboxClient.ApiException.class, () -> api.deletionState(operation, ID));
        for (String state : List.of("queued", "running")) {
            transport.reply(200, response.replace("succeeded", state));
            assertEquals(InstaboxClient.OperationState.PENDING, api.deletionState(operation, ID));
        }
        transport.reply(200, response.replace("succeeded", "failed"));
        assertEquals(InstaboxClient.OperationState.FAILED, api.deletionState(operation, ID));
        transport.reply(200, response);
        assertEquals(InstaboxClient.OperationState.SUCCEEDED, api.deletionState(operation, ID));
        assertTrue(transport.requests.stream()
                .allMatch(request -> request.method().equals("GET")
                        && request.uri().toString().equals(ENDPOINT + "/v1/operations/" + operation + "?wait=25s")));
    }

    @Test
    public void malformedMachineAndWrongIdentityCannotBecomeAcceptedState() {
        for (String reply : List.of(
                "null",
                "[]",
                "{\"id\":\"" + ID + "\"}",
                machine(OTHER_ID, "fixture-agent"),
                machine(ID, "fixture-agent").replace("true", "\"true\""),
                machine(ID, "fixture-agent").replace("running", "unexpected"))) {
            RecordingClient transport = new RecordingClient();
            transport.reply(200, reply);
            assertThrows(IOException.class, () -> client(transport).get(ID));
        }
    }

    @Test
    public void providerFailuresExposeStatusWithoutBodyOrCredential() {
        for (int status : List.of(301, 401, 403, 409, 429, 503)) {
            RecordingClient transport = new RecordingClient();
            transport.reply(status, "secret-provider-body " + CREDENTIAL);
            InstaboxClient.ApiException error = assertThrows(
                    InstaboxClient.ApiException.class, () -> client(transport).get(ID));
            assertEquals(status, error.statusCode());
            assertFalse(error.toString().contains(CREDENTIAL));
            assertFalse(error.toString().contains("secret-provider-body"));
            assertNull(error.getCause());
            assertEquals(1, transport.requests.size());
        }
    }

    @Test
    public void sshGatewayAcceptsOnlyThePinnedKeyWithEitherValidPaddingForm() throws Exception {
        byte[] key = "fixture-ssh-host-key".getBytes(StandardCharsets.US_ASCII);
        String fingerprint = "SHA256:cF3ViNKmHCLCzgaLYujJzCQ8aUzuWxpHgKAJCFim86w";
        assertTrue(InstaboxLauncher.verifyHostKey(fingerprint, key));
        assertTrue(InstaboxLauncher.verifyHostKey(fingerprint + "=", key));
        assertFalse(InstaboxLauncher.verifyHostKey(fingerprint + "==", key));
        key[0]++;
        assertFalse(InstaboxLauncher.verifyHostKey(fingerprint, key));
        assertFalse(InstaboxLauncher.verifyHostKey(fingerprint + "=", key));
    }

    @Test
    public void sshReplyMustBindMachineGatewayFingerprintAndToken() throws Exception {
        String token = "ibssh_syntheticfixture00000000000000";
        String valid = "{\"id\":\"" + TOKEN_ID + "\",\"machineId\":\"" + ID
                + "\",\"host\":\"ssh.provider.invalid\",\"port\":2222,\"token\":\"" + token
                + "\",\"hostKeyFingerprint\":\"SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}";
        RecordingClient transport = new RecordingClient();
        transport.reply(201, valid);
        transport.reply(204, "");
        InstaboxClient api = client(transport);
        InstaboxClient.SshToken result = api.sshToken(ID);
        assertEquals(token, result.token());
        assertEquals("ssh.provider.invalid", result.host());
        assertEquals(2222, result.port());
        assertFalse(result.toString().contains(token));
        api.revokeToken(ID, result.tokenId());
        assertEquals("DELETE", transport.requests.get(1).method());
        assertEquals(
                "/v1/machines/" + ID + "/ssh-tokens/" + TOKEN_ID,
                transport.requests.get(1).uri().getPath());
        for (String malformed : List.of(
                valid.replace(ID, OTHER_ID),
                valid.replace("ssh.provider.invalid", "https://ssh.provider.invalid"),
                valid.replace("ssh.provider.invalid", "bad host.invalid"),
                valid.replace("ssh.provider.invalid", "-bad.invalid"),
                valid.replace("ssh.provider.invalid", "x".repeat(254)),
                valid.replace("SHA256:", "MD5:"),
                valid.replace("2222", "\"2222\""))) {
            RecordingClient rejected = new RecordingClient();
            rejected.reply(201, malformed);
            assertThrows(IOException.class, () -> client(rejected).sshToken(ID));
        }
    }

    @Test
    public void uploadChecksTheExactBytesPathSizeAndDigest() throws Exception {
        byte[] content = "abc".getBytes(StandardCharsets.UTF_8);
        String digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        String receipt = "{\"path\":\"/data/agent.jar\",\"size\":3,\"sha256\":\"" + digest + "\"}";
        RecordingClient transport = new RecordingClient();
        transport.reply(201, receipt);
        client(transport).upload(ID, "/data/agent.jar", content);
        assertEquals("abc", readBody(transport.requests.getFirst()));
        assertEquals(
                "path=%2Fdata%2Fagent.jar&parents=true&mode=0600",
                transport.requests.getFirst().uri().getRawQuery());
        for (String wrong : List.of(
                receipt.replace("agent.jar", "other.jar"),
                receipt.replace(":3", ":4"),
                receipt.replace(digest, "0".repeat(64)))) {
            RecordingClient rejected = new RecordingClient();
            rejected.reply(201, wrong);
            assertThrows(IOException.class, () -> client(rejected).upload(ID, "/data/agent.jar", content));
        }
    }

    @Test
    public void windowsUploadUsesBoundedTextAndRequiresTheFullFileDigest() throws Exception {
        byte[] jar = new byte[1024 * 1024 + 7];
        for (int i = 0; i < jar.length; i++) jar[i] = (byte) (i * 13 + (i >> 19));
        String digest = InstaboxClient.digest(jar);
        String success = "{\"stdout\":\"\",\"stderr\":\"\",\"exitCode\":0,\"timedOut\":false,\"truncated\":false}";
        RecordingClient transport = new RecordingClient();
        transport.reply(200, success);
        transport.reply(200, success);
        transport.reply(200, success.replace("\"stdout\":\"\"", "\"stdout\":\"" + digest + "\\r\\n\""));
        InstaboxWindows.upload(client(transport), ID, "C:\\Agent Work", jar);
        assertEquals(3, transport.requests.size());
        var bytes = new ByteArrayOutputStream();
        for (var request : transport.requests) {
            assertEquals("POST", request.method());
            assertEquals("/v1/machines/" + ID + "/exec", request.uri().getPath());
            JSONObject body = JSONObject.fromObject(readBody(request));
            String input = body.getString("stdin");
            assertTrue(input.length() < 1024 * 1024);
            bytes.write(java.util.Base64.getDecoder().decode(input));
        }
        assertArrayEquals(jar, bytes.toByteArray());
        byte[] small = {0, 13, -1};
        String correct = InstaboxClient.digest(small);
        for (String receipt : List.of("", digest, "0".repeat(64), correct + "0", correct + "\\nextra")) {
            var rejected = new RecordingClient();
            rejected.reply(200, success.replace("\"stdout\":\"\"", "\"stdout\":\"" + receipt + "\""));
            assertThrows(
                    IOException.class, () -> InstaboxWindows.upload(client(rejected), ID, "C:\\Agent Work", small));
        }
        var failed = new RecordingClient();
        failed.reply(200, success.replace("\"exitCode\":0", "\"exitCode\":1"));
        assertThrows(
                InstaboxClient.PreparationFailedException.class,
                () -> InstaboxWindows.upload(client(failed), ID, "C:\\Agent Work", jar));
        assertEquals(1, failed.requests.size());
    }

    @Test
    public void preparationRequiresSuccessfulCompleteExecution() throws Exception {
        String successful =
                "{\"stdout\":\"private output\",\"stderr\":\"\",\"exitCode\":0,\"timedOut\":false,\"truncated\":false}";
        RecordingClient transport = new RecordingClient();
        transport.reply(200, successful);
        client(transport).execute(ID, "java -version", 60);
        JSONObject body = JSONObject.fromObject(readBody(transport.requests.getFirst()));
        assertEquals("java -version", body.getString("cmd"));
        assertFalse(body.has("stdin"));
        assertEquals(60, body.getInt("timeoutSeconds"));
        for (String failed : List.of(
                successful.replace("\"exitCode\":0", "\"exitCode\":1"),
                successful.replace("\"timedOut\":false", "\"timedOut\":true"),
                successful.replace("\"truncated\":false", "\"truncated\":true"))) {
            RecordingClient rejected = new RecordingClient();
            rejected.reply(200, failed);
            IOException error = assertThrows(
                    InstaboxClient.PreparationFailedException.class,
                    () -> client(rejected).execute(ID, "java -version", 60));
            assertFalse(error.toString().contains("private output"));
            assertEquals(1, rejected.requests.size());
        }
        RecordingClient malformed = new RecordingClient();
        malformed.reply(200, "{}");
        IOException invalid =
                assertThrows(IOException.class, () -> client(malformed).execute(ID, "java -version", 60));
        assertFalse(invalid instanceof InstaboxClient.PreparationFailedException);
        assertEquals(1, malformed.requests.size());
    }

    @Test
    public void invalidOriginsAndIdentifiersDoNotSendRequests() {
        RecordingClient transport = new RecordingClient();
        for (String endpoint : List.of(
                "http://provider.invalid",
                "https://user:password@provider.invalid",
                "https://provider.invalid/path",
                "https://provider.invalid/?token=secret",
                "https://provider.invalid/#fragment",
                "https://provider.invalid:0",
                "https://provider.invalid:65536")) {
            assertThrows(IllegalArgumentException.class, () -> new InstaboxClient(endpoint, CREDENTIAL, transport));
        }
        assertThrows(IllegalArgumentException.class, () -> client(transport).get("../other"));
        assertTrue(transport.requests.isEmpty());
    }

    private static InstaboxClient client(RecordingClient transport) {
        return new InstaboxClient(ENDPOINT, CREDENTIAL, transport);
    }

    private static String machine(String id, String name) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"state\":\"running\",\"runtime\":{\"ready\":true}}";
    }

    static String readBody(HttpRequest request) {
        CompletableFuture<String> text = new CompletableFuture<>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                bytes.writeBytes(chunk);
            }

            @Override
            public void onError(Throwable error) {
                text.completeExceptionally(error);
            }

            @Override
            public void onComplete() {
                text.complete(bytes.toString(StandardCharsets.UTF_8));
            }
        });
        return text.join();
    }

    /** Exercises the real request/response boundary without changing TLS policy or starting a live provider. */
    static class RecordingClient extends HttpClient {
        private record Reply(int status, String body) {}

        private final ArrayDeque<Reply> replies = new ArrayDeque<>();
        final List<HttpRequest> requests = new ArrayList<>();

        void reply(int status, String body) {
            replies.add(new Reply(status, body));
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException {
            requests.add(request);
            Reply reply = replies.remove();
            HttpResponse.BodySubscriber<T> subscriber = handler.apply(new HttpResponse.ResponseInfo() {
                @Override
                public int statusCode() {
                    return reply.status();
                }

                @Override
                public HttpHeaders headers() {
                    return HttpHeaders.of(Map.of(), (a, b) -> true);
                }

                @Override
                public Version version() {
                    return Version.HTTP_1_1;
                }
            });
            subscriber.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long amount) {}

                @Override
                public void cancel() {}
            });
            subscriber.onNext(List.of(ByteBuffer.wrap(reply.body().getBytes(StandardCharsets.UTF_8))));
            subscriber.onComplete();
            T body = subscriber.getBody().toCompletableFuture().join();
            return new HttpResponse<T>() {
                @Override
                public int statusCode() {
                    return reply.status();
                }

                @Override
                public HttpRequest request() {
                    return request;
                }

                @Override
                public Optional<HttpResponse<T>> previousResponse() {
                    return Optional.empty();
                }

                @Override
                public HttpHeaders headers() {
                    return HttpHeaders.of(Map.of(), (a, b) -> true);
                }

                @Override
                public T body() {
                    return body;
                }

                @Override
                public Optional<SSLSession> sslSession() {
                    return Optional.empty();
                }

                @Override
                public URI uri() {
                    return request.uri();
                }

                @Override
                public Version version() {
                    return Version.HTTP_1_1;
                }
            };
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request,
                HttpResponse.BodyHandler<T> handler,
                HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.of(Duration.ofSeconds(15));
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLParameters sslParameters() {
            return new SSLParameters();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }
}
