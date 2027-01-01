package io.jenkins.plugins.instabox;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;

/** A bounded client for the documented InstaBox API. Response bodies never enter errors. */
public final class InstaboxClient {
    private static final int RESPONSE_LIMIT = 2 * 1024 * 1024;
    private static final Set<String> STATES = Set.of(
            "creating",
            "starting",
            "running",
            "stopping",
            "stopped",
            "suspending",
            "suspended",
            "resuming",
            "deleting",
            "error");
    private final URI endpoint;
    private final String apiKey;
    private final HttpClient http;

    public InstaboxClient(String endpoint, String apiKey) {
        this(
                endpoint,
                apiKey,
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(15))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build());
    }

    InstaboxClient(String endpoint, String apiKey, HttpClient http) {
        URI uri = URI.create(InstaboxValidation.validateEndpoint(endpoint));
        if (apiKey == null || apiKey.isBlank() || apiKey.indexOf('\r') >= 0 || apiKey.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("An API credential is required");
        }
        if (http.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException("API redirects must be disabled");
        }
        this.endpoint = uri.resolve("/");
        this.apiKey = apiKey;
        this.http = http;
    }

    public record Machine(String id, String name, String state, boolean ready, String creationOperationId) {
        public Machine(String id, String name, String state, boolean ready) {
            this(id, name, state, ready, null);
        }
    }

    public record SshToken(String host, int port, String token, String hostKeyFingerprint, String tokenId) {
        @Override
        public String toString() {
            return "SshToken[redacted]";
        }
    }

    public static final class ApiException extends IOException {
        private final int statusCode;
        private final boolean capacityRefused;

        ApiException(int statusCode, String operation, boolean capacityRefused) {
            super("InstaBox " + operation + " failed (HTTP " + statusCode + ")");
            this.statusCode = statusCode;
            this.capacityRefused = capacityRefused;
        }

        public int statusCode() {
            return statusCode;
        }

        /** The provider refused the request for now and documents that nothing was created. */
        boolean capacityRefused() {
            return capacityRefused;
        }
    }

    static String createRequest(
            String name, String template, int vcpus, int memoryMiB, int maxRunMinutes, int provisioningSeconds) {
        requireName(name);
        InstaboxValidation.validateTemplate(template);
        InstaboxValidation.validateSize(vcpus, memoryMiB);
        JSONObject body = new JSONObject();
        body.put("name", name);
        body.put("templateId", template);
        if (InstaboxProfile.macTemplate(template)) {
            if (vcpus != 0) throw new IllegalArgumentException("Mac reservations use the template size");
            body.put("macPerMinute", true);
        }
        if (vcpus != 0) {
            body.put("vcpus", vcpus);
            body.put("memMiB", memoryMiB);
        }
        return finishCreateRequest(body, maxRunMinutes, provisioningSeconds);
    }

    static String snapshotCreateRequest(
            String name, InstaboxMachineConfiguration configuration, int maxRunMinutes, int provisioningSeconds) {
        requireName(name);
        JSONObject body = new JSONObject();
        body.put("name", name);
        body.put("snapshotId", configuration.getSnapshotId());
        body.put("vcpus", configuration.getVcpus());
        body.put("memMiB", configuration.getMemoryMiB());
        return finishCreateRequest(body, maxRunMinutes, provisioningSeconds);
    }

    /** Applies the shared lifetime and secret-isolation policy to new creation requests. */
    private static String finishCreateRequest(JSONObject body, int maxRunMinutes, int provisioningSeconds) {
        InstaboxValidation.validateRuntime(maxRunMinutes);
        InstaboxValidation.range(
                provisioningSeconds, 1, InstaboxValidation.MAX_PROVISIONING_MINUTES * 60, "provisioning timeout");
        // Jenkins bounds execution; expiry also covers controller loss. Provider pause settings remain plan defaults.
        body.put("deleteAfterSeconds", maxRunMinutes * 60 + provisioningSeconds + 900);
        body.put("vault", false);
        body.put("secrets", new JSONArray());
        body.put("envSecrets", new JSONArray());
        return body.toString();
    }

    Machine create(String name, String requestBody, String idempotencyKey) throws IOException, InterruptedException {
        requireName(name);
        if (requestBody == null || requestBody.isBlank())
            throw new IOException("Persisted creation request unavailable");
        if (!name.equals(string(json(requestBody.getBytes(StandardCharsets.UTF_8)), "name"))) {
            throw new IOException("Persisted creation request ownership mismatch");
        }
        if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Invalid provisioning identity");
        }
        // Replay exactly the persisted bytes. Never rebuild an in-flight request after an upgrade.
        JSONObject result = json(call(
                "POST",
                "/v1/machines",
                requestBody.getBytes(StandardCharsets.UTF_8),
                "application/json",
                idempotencyKey,
                null,
                45,
                Set.of(202)));
        if (!"create".equals(string(result, "type"))) throw invalid();
        String id = string(result, "machineId");
        requireResponseId(id, "m_");
        String operationId = string(result, "id");
        requireResponseId(operationId, "op_");
        return new Machine(id, name, "creating", false, operationId);
    }

    void awaitCreation(String operationId, String machineId, long deadline) throws IOException, InterruptedException {
        requireId(operationId, "op_");
        requireId(machineId, "m_");
        long remainingMillis = Math.max(0, deadline - System.currentTimeMillis());
        long monotonicDeadline =
                System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(remainingMillis);
        while (System.nanoTime() < monotonicDeadline) {
            OperationState state = operationState(operationId, machineId, "create");
            if (state == OperationState.SUCCEEDED) return;
            if (state == OperationState.FAILED) throw new CreationFailedException();
        }
        throw new IOException("InstaBox creation operation deadline expired");
    }

    enum OperationState {
        PENDING,
        SUCCEEDED,
        FAILED
    }

    private OperationState operationState(String operationId, String machineId, String type)
            throws IOException, InterruptedException {
        JSONObject operation = json(
                call("GET", "/v1/operations/" + operationId + "?wait=25s", null, null, null, null, 40, Set.of(200)));
        if (!operationId.equals(string(operation, "id"))
                || !machineId.equals(string(operation, "machineId"))
                || !type.equals(string(operation, "type"))) throw invalid();
        return switch (string(operation, "state")) {
            case "succeeded" -> OperationState.SUCCEEDED;
            case "failed" -> OperationState.FAILED;
            case "queued", "running" -> OperationState.PENDING;
            default -> throw invalid();
        };
    }

    OperationState deletionState(String operationId, String machineId) throws IOException, InterruptedException {
        requireId(operationId, "op_");
        requireId(machineId, "m_");
        return operationState(operationId, machineId, "delete");
    }

    static final class CreationFailedException extends IOException {
        CreationFailedException() {
            super("InstaBox creation operation failed");
        }
    }

    /** Grows /data on a running machine. Creation accepts only the template disk size. */
    public void resizeDisk(String id, int sizeGiB) throws IOException, InterruptedException {
        requireId(id, "m_");
        InstaboxValidation.range(sizeGiB, 1, InstaboxValidation.MAX_DISK_GIB, "InstaBox disk size");
        int current = diskSize(id);
        if (current == sizeGiB) return;
        if (current > sizeGiB) throw new IOException("Requested disk size would shrink the owned machine");
        byte[] body = ("{\"persistentDiskGiB\":" + sizeGiB + ",\"metadata\":null}").getBytes(StandardCharsets.UTF_8);
        call(
                "PATCH",
                "/v1/machines/" + id,
                body,
                "application/json",
                "resize-" + id + "-" + sizeGiB,
                null,
                45,
                Set.of(200, 202));
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(5);
        while (true) {
            if (diskSize(id) == sizeGiB) return;
            if (System.nanoTime() >= deadline) throw new IOException("InstaBox disk resize deadline expired");
            java.util.concurrent.TimeUnit.SECONDS.sleep(2);
        }
    }

    private int diskSize(String id) throws IOException, InterruptedException {
        JSONObject object = json(call("GET", "/v1/machines/" + id, null, null, null, null, 45, Set.of(200)));
        if (!id.equals(machine(object).id())
                || !(object.get("storage") instanceof JSONObject storage)
                || !(storage.get("sizeGiB") instanceof Integer size)
                || size < 1) throw invalid();
        return size;
    }

    public Optional<Machine> findByName(String name) throws IOException, InterruptedException {
        requireName(name);
        Set<String> cursors = new HashSet<>();
        Set<String> ids = new HashSet<>();
        Machine found = null;
        String cursor = null;
        for (int page = 0; page < 100; page++) {
            String query = "/v1/machines?limit=100" + (cursor == null ? "" : "&cursor=" + encode(cursor));
            JSONObject result = json(call("GET", query, null, null, null, null, 45, Set.of(200)));
            Object rawMachines = result.get("machines");
            if (!(rawMachines instanceof JSONArray machines) || !result.containsKey("nextCursor")) throw invalid();
            for (Object raw : machines) {
                if (!(raw instanceof JSONObject object)) throw invalid();
                Machine machine = machine(object);
                if (!ids.add(machine.id())) throw invalid();
                if (name.equals(machine.name())) {
                    if (found != null) throw new IOException("InstaBox machine name is ambiguous");
                    found = machine;
                }
            }
            Object rawCursor = result.get("nextCursor");
            if (rawCursor == null || rawCursor == net.sf.json.JSONNull.getInstance()) return Optional.ofNullable(found);
            if (!(rawCursor instanceof String next) || next.isBlank() || next.length() > 4096 || !cursors.add(next))
                throw invalid();
            cursor = next;
        }
        throw new IOException("InstaBox machine listing exceeded its page bound");
    }

    public Optional<Machine> get(String id) throws IOException, InterruptedException {
        requireId(id, "m_");
        byte[] response = call("GET", "/v1/machines/" + id, null, null, null, null, 45, Set.of(200, 404));
        if (response == null) return Optional.empty();
        Machine machine = machine(json(response));
        if (!id.equals(machine.id())) throw invalid();
        return Optional.of(machine);
    }

    Optional<Machine> ownedMachine(String id, String name) throws IOException, InterruptedException {
        requireName(name);
        Optional<Machine> machine = get(id);
        if (machine.isEmpty()) return machine;
        if (!name.equals(machine.get().name())) throw new IOException("InstaBox machine ownership does not match");
        if ("creating".equals(machine.get().state()))
            throw new IOException("Owned machine creation is still in progress");
        return machine;
    }

    // The caller persists the verified owner and attempt before sending this request.
    String requestDeletion(String id, String failedOperation) throws IOException, InterruptedException {
        requireId(id, "m_");
        if (failedOperation != null) requireId(failedOperation, "op_");
        String key = "delete-" + id + (failedOperation == null ? "" : "-" + failedOperation);
        JSONObject operation = json(call("DELETE", "/v1/machines/" + id, null, null, key, id, 45, Set.of(202)));
        if (!id.equals(string(operation, "machineId")) || !"delete".equals(string(operation, "type"))) throw invalid();
        String operationId = string(operation, "id");
        requireResponseId(operationId, "op_");
        if (operationId.equals(failedOperation)) throw invalid();
        return operationId;
    }

    public SshToken sshToken(String id) throws IOException, InterruptedException {
        requireId(id, "m_");
        JSONObject body = new JSONObject();
        body.put("name", "jenkins-agent");
        body.put("ttlSeconds", 3600);
        JSONObject token = json(call(
                "POST",
                "/v1/machines/" + id + "/ssh-tokens",
                body.toString().getBytes(StandardCharsets.UTF_8),
                "application/json",
                null,
                null,
                45,
                Set.of(201)));
        if (!id.equals(string(token, "machineId"))) throw invalid();
        String tokenId = string(token, "id");
        requireResponseId(tokenId, "cn_");
        String host = string(token, "host");
        String value = string(token, "token");
        String fingerprint = string(token, "hostKeyFingerprint");
        int port = integer(token, "port");
        // The authenticated API selects the SSH gateway, which can differ from the API origin.
        // The launcher also requires this response's host-key fingerprint before authentication.
        if (host.length() > 253
                || !host.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
                        + "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+")
                || port < 1
                || port > 65535
                || !value.matches("ibssh_[A-Za-z0-9_-]{16,512}")
                || !fingerprint.matches("SHA256:[A-Za-z0-9+/]{43}=?")) throw invalid();
        return new SshToken(host, port, value, fingerprint, tokenId);
    }

    public void revokeToken(String machineId, String tokenId) throws IOException, InterruptedException {
        requireId(machineId, "m_");
        requireId(tokenId, "cn_");
        call(
                "DELETE",
                "/v1/machines/" + machineId + "/ssh-tokens/" + tokenId,
                null,
                null,
                null,
                null,
                45,
                Set.of(204, 404));
    }

    public void upload(String machineId, String path, byte[] bytes) throws IOException, InterruptedException {
        requireId(machineId, "m_");
        InstaboxValidation.validatePath(path);
        if (bytes == null || bytes.length > 64 * 1024 * 1024) {
            throw new IllegalArgumentException("Invalid agent upload");
        }
        JSONObject uploaded = json(call(
                "PUT",
                "/v1/machines/" + machineId + "/files?path=" + encode(path) + "&parents=true&mode=0600",
                bytes,
                "application/octet-stream",
                null,
                null,
                90,
                Set.of(200, 201)));
        if (!path.equals(string(uploaded, "path"))
                || integer(uploaded, "size") != bytes.length
                || !digest(bytes).equals(string(uploaded, "sha256"))) throw invalid();
    }

    public void execute(String machineId, String command, int timeoutSeconds) throws IOException, InterruptedException {
        execute(machineId, command, timeoutSeconds, null);
    }

    String execute(String machineId, String command, int timeoutSeconds, String stdin)
            throws IOException, InterruptedException {
        requireId(machineId, "m_");
        if (command == null
                || command.isBlank()
                || timeoutSeconds < 1
                || timeoutSeconds > InstaboxValidation.MAX_COMMAND_SECONDS) {
            throw new IllegalArgumentException("Invalid agent preparation command");
        }
        JSONObject body = new JSONObject();
        body.put("cmd", command);
        if (stdin != null) body.put("stdin", stdin);
        body.put("timeoutSeconds", timeoutSeconds);
        JSONObject result = json(call(
                "POST",
                "/v1/machines/" + machineId + "/exec",
                body.toString().getBytes(StandardCharsets.UTF_8),
                "application/json",
                null,
                null,
                timeoutSeconds + 15,
                Set.of(200)));
        String stdout = string(result, "stdout");
        string(result, "stderr");
        if (integer(result, "exitCode") != 0 || bool(result, "timedOut") || bool(result, "truncated")) {
            throw new PreparationFailedException();
        }
        return stdout;
    }

    static final class PreparationFailedException extends IOException {
        PreparationFailedException() {
            super("InstaBox agent preparation did not complete successfully");
        }
    }

    private byte[] call(
            String method,
            String path,
            byte[] body,
            String contentType,
            String idempotencyKey,
            String confirmDelete,
            int timeoutSeconds,
            Set<Integer> accepted)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint.resolve(path))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("X-API-Key", apiKey)
                .header("Accept", "application/json");
        if (contentType != null) request.header("Content-Type", contentType);
        if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey);
        if (confirmDelete != null) request.header("X-Confirm-Delete", confirmDelete);
        request.method(
                method,
                body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        HttpResponse<byte[]> response;
        try {
            response = http.send(request.build(), info -> new LimitedBody());
        } catch (IOException failure) {
            throw new IOException("InstaBox API transport failed");
        }
        if (!accepted.contains(response.statusCode())) {
            throw new ApiException(
                    response.statusCode(), method, capacityRefused(response.statusCode(), response.body()));
        }
        if (response.statusCode() == 404 || response.statusCode() == 204) return null;
        return response.body();
    }

    /** A proxy can answer after the provider accepted the request, so require the provider's own refusal code. */
    private static boolean capacityRefused(int status, byte[] body) {
        Set<String> refusals =
                switch (status) {
                    case 429 -> Set.of("quota_exceeded", "rate_limited", "concurrency_limit");
                    case 503 -> Set.of("no_capacity", "template_unavailable");
                    default -> Set.of();
                };
        if (refusals.isEmpty()) return false;
        try {
            return json(body).get("error") instanceof JSONObject error && refusals.contains(string(error, "code"));
        } catch (IOException unrecognized) {
            return false;
        }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> chunks) {
            for (ByteBuffer chunk : chunks) {
                if (chunk.remaining() > RESPONSE_LIMIT - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(invalid());
                    return;
                }
                byte[] value = new byte[chunk.remaining()];
                chunk.get(value);
                bytes.writeBytes(value);
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }

    private static JSONObject json(byte[] bytes) throws IOException {
        if (bytes == null) return null;
        try {
            JSONObject object = JSONObject.fromObject(new String(bytes, StandardCharsets.UTF_8));
            if (object.isNullObject()) throw invalid();
            return object;
        } catch (net.sf.json.JSONException invalidJson) {
            throw invalid();
        }
    }

    private static Machine machine(JSONObject object) throws IOException {
        String id = string(object, "id");
        requireResponseId(id, "m_");
        String name = string(object, "name");
        if (!InstaboxMachineName.isValid(name)) throw invalid();
        String state = string(object, "state");
        if (!STATES.contains(state) || !(object.get("runtime") instanceof JSONObject runtime)) throw invalid();
        boolean ready = bool(runtime, "ready");
        if (ready && !"running".equals(state)) throw invalid();
        return new Machine(id, name, state, ready);
    }

    private static String string(JSONObject object, String key) throws IOException {
        if (object == null || !(object.get(key) instanceof String value)) throw invalid();
        return value;
    }

    private static boolean bool(JSONObject object, String key) throws IOException {
        if (!(object.get(key) instanceof Boolean value)) throw invalid();
        return value;
    }

    private static int integer(JSONObject object, String key) throws IOException {
        Object raw = object.get(key);
        if (!(raw instanceof Integer value)) throw invalid();
        return value;
    }

    private static void requireName(String name) {
        if (!InstaboxMachineName.isValid(name)) throw new IllegalArgumentException("Invalid machine name");
    }

    private static void requireId(String id, String prefix) {
        if (id == null || !id.matches(prefix + "[a-z0-9]{26}"))
            throw new IllegalArgumentException("Invalid provider identifier");
    }

    private static void requireResponseId(String id, String prefix) throws IOException {
        if (!id.matches(prefix + "[a-z0-9]{26}")) throw invalid();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static IOException invalid() {
        return new IOException("InstaBox returned an invalid API response");
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }
}
