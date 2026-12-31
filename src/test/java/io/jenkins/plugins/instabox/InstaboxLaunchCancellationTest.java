package io.jenkins.plugins.instabox;

import static io.jenkins.plugins.instabox.InstaboxCloudConfigurationTest.cloudState;
import static io.jenkins.plugins.instabox.InstaboxCloudConfigurationTest.linuxProfile;
import static org.junit.Assert.*;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Result;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.slaves.SlaveComputer;
import hudson.util.Secret;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import jenkins.test.https.KeyStoreManager;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.jvnet.hudson.test.JenkinsRule;

/** Cancels real builds while the real launcher waits on a loopback provider. */
public class InstaboxLaunchCancellationTest {
    private static final String MACHINE = "/v1/machines/m_" + "0".repeat(26);
    private static final String CREATE = "op_" + "1".repeat(26);
    private static final String DELETE = "op_" + "2".repeat(26);
    private static final String TOKEN = "cn_" + "3".repeat(26);
    private static final String SHA = "a".repeat(40);

    @Rule
    public JenkinsRule jenkins = new JenkinsRule();

    @Rule
    public TemporaryFolder files = new TemporaryFolder();

    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private volatile String heldRequest;
    private volatile String machineName;
    private volatile boolean deletionRequested;
    private volatile boolean rejectCreate;
    private volatile int commandExitCode;
    private volatile String deletionState = "succeeded";
    private SSLContext originalContext;
    private HttpsServer provider;
    private InstaboxCloud cloud;
    private WorkflowRun run;
    private InstaboxAgent agent;
    private SlaveComputer computer;

    @Before
    public void startProvider() throws Exception {
        var tls = new KeyStoreManager(certificate(), "changeit");
        originalContext = SSLContext.getDefault();
        SSLContext.setDefault(tls.buildClientSSLContext());
        provider = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        provider.setHttpsConfigurator(new HttpsConfigurator(tls.buildServerSSLContext()));
        provider.setExecutor(workers);
        provider.createContext("/", this::respond);
        provider.start();
        var credentials = SystemCredentialsProvider.getInstance();
        credentials
                .getCredentials()
                .add(new StringCredentialsImpl(
                        CredentialsScope.SYSTEM, "fixture-credential", null, Secret.fromString("fixture-value")));
        credentials.save();
    }

    @After
    public void stopProvider() {
        release.countDown();
        provider.stop(0);
        workers.shutdownNow();
        SSLContext.setDefault(originalContext);
    }

    private Path certificate() throws Exception {
        Path store = files.getRoot().toPath().resolve("provider.p12");
        var keytool = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "keytool")
                                .toString(),
                        "-genkeypair",
                        "-keystore",
                        store.toString(),
                        "-storetype",
                        "PKCS12",
                        "-storepass",
                        "changeit",
                        "-keyalg",
                        "EC",
                        "-dname",
                        "CN=localhost",
                        "-ext",
                        "SAN=dns:localhost",
                        "-validity",
                        "2")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        assertTrue("keytool did not finish", keytool.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, keytool.exitValue());
        return store;
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            String request =
                    exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            requests.add(request);
            if (request.equals(heldRequest)) {
                entered.countDown();
                if (!release.await(60, TimeUnit.SECONDS)) throw new IOException("Fixture reply was not released");
            }
            JSONObject reply = new JSONObject();
            int status = 200;
            if (rejectCreate && request.equals("POST /v1/machines")) {
                status = 403;
            } else if (request.equals("POST /v1/machines")) {
                machineName = JSONObject.fromObject(new String(body, StandardCharsets.UTF_8))
                        .getString("name");
                reply = operation(CREATE, "create", "queued");
                status = 202;
            } else if (request.equals("GET /v1/operations/" + CREATE)) {
                reply = operation(CREATE, "create", "succeeded");
            } else if (request.equals("GET /v1/operations/" + DELETE)) {
                reply = operation(DELETE, "delete", deletionState);
            } else if (request.equals("DELETE " + MACHINE)) {
                deletionRequested = true;
                reply = operation(DELETE, "delete", "queued");
                status = 202;
            } else if (request.equals("GET " + MACHINE)) {
                if (deletionRequested && deletionState.equals("succeeded")) status = 404;
                reply.put("id", MACHINE.substring("/v1/machines/".length()));
                reply.put("name", machineName);
                reply.put("state", "running");
                reply.put("runtime", JSONObject.fromObject("{\"ready\":true}"));
            } else if (request.equals("POST " + MACHINE + "/exec")) {
                reply.put("exitCode", commandExitCode);
                reply.put("stdout", "");
                reply.put("stderr", "");
                reply.put("timedOut", false);
                reply.put("truncated", false);
            } else if (request.equals("PUT " + MACHINE + "/files")) {
                reply.put("path", "/data/fixture-agent/agent.jar");
                reply.put("size", body.length);
                reply.put("sha256", InstaboxClient.digest(body));
            } else if (request.equals("POST " + MACHINE + "/ssh-tokens")) {
                status = 201;
                reply.put("id", TOKEN);
                reply.put("machineId", MACHINE.substring("/v1/machines/".length()));
                reply.put("host", "127.0.0.1");
                reply.put("port", provider.getAddress().getPort());
                reply.put("token", "ibssh_syntheticfixture00000000000000");
                reply.put("hostKeyFingerprint", "SHA256:" + "A".repeat(43));
            } else {
                status = 500;
            }
            byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private static JSONObject operation(String id, String type, String state) {
        var operation = new JSONObject();
        operation.put("id", id);
        operation.put("machineId", MACHINE.substring("/v1/machines/".length()));
        operation.put("type", type);
        operation.put("state", state);
        return operation;
    }

    private static void await(String message, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.call()) {
            assertTrue(message, System.nanoTime() < deadline);
            TimeUnit.MILLISECONDS.sleep(50);
        }
    }

    private long count(String request) {
        return requests.stream().filter(request::equals).count();
    }

    private void launchUntil(String request) throws Exception {
        heldRequest = request;
        cloud = new InstaboxCloud(
                "fixture-cloud",
                "https://localhost:" + provider.getAddress().getPort(),
                "fixture-credential",
                1,
                List.of(linuxProfile("ci", "/data/fixture-agent", 2, 4096, 15)));
        jenkins.jenkins.clouds.add(cloud);
        var job = jenkins.createProject(WorkflowJob.class, "fixture-cancel");
        String workflow = """
                {"repository":"fixture/application","branch":"main","sourceSha":"%s"}
                """.formatted(SHA);
        job.addProperty(new ParametersDefinitionProperty(
                new StringParameterDefinition("SOURCE_SHA", SHA),
                new StringParameterDefinition("WORKFLOW_CONFIGURATION", workflow)));
        job.setDefinition(new CpsFlowDefinition("node(instaboxAllocate()) { echo 'Unexpected work' }", true));
        var admission = InstaboxBuildConfiguration.reserveProfile(
                cloud.name, job.getFullName(), job.getNextBuildNumber(), "SOURCE_SHA", SHA, "fixture-linux");
        run = job.scheduleBuild2(
                        0,
                        new ParametersAction(
                                new StringParameterValue("SOURCE_SHA", SHA),
                                new StringParameterValue("WORKFLOW_CONFIGURATION", workflow)),
                        admission)
                .getStartCondition()
                .get(30, TimeUnit.SECONDS);
        assertTrue("The launcher did not reach " + request, entered.await(60, TimeUnit.SECONDS));
        agent = (InstaboxAgent) jenkins.jenkins.getNode(admission.getExpectedNodeName());
        computer = (SlaveComputer) agent.toComputer();
    }

    private void cancelDuring(String request) throws Exception {
        launchUntil(request);
        run.doStop();
        jenkins.assertBuildStatus(Result.ABORTED, jenkins.waitForCompletion(run));
        await("Cancellation did not retire the agent", agent::isRetiring);
    }

    private void finishLaunch() throws Exception {
        release.countDown();
        await("The canceled launch did not finish", () -> !computer.isConnecting());
    }

    private void assertDeletedWithoutBlamingTheProfile() throws Exception {
        await("Cleanup did not remove the agent", () -> jenkins.jenkins.getNode(agent.getNodeName()) == null);
        assertEquals(1, count("POST /v1/machines"));
        assertEquals(1, count("DELETE " + MACHINE));
        var report = run.getAction(InstaboxRunAction.class);
        assertEquals("DELETED", report.getCleanup());
        assertFalse(report.isSuccessful());
        assertEquals("", cloud.getProvisioningProblem());
        assertEquals(1, cloud.provision(cloudState("fixture-linux"), 1).size());
    }

    @Test
    public void cancelingACreateDeletesItsMachineWithoutDelayingTheNextBuild() throws Exception {
        cancelDuring("POST /v1/machines");
        finishLaunch();
        assertDeletedWithoutBlamingTheProfile();
        assertEquals(0, count("POST " + MACHINE + "/exec"));
    }

    @Test
    public void rejectedCreateAfterCancellationLeavesTheProfileAvailable() throws Exception {
        rejectCreate = true;
        cancelDuring("POST /v1/machines");
        finishLaunch();
        await("The rejected node was not removed", () -> jenkins.jenkins.getNode(agent.getNodeName()) == null);
        assertEquals(List.of("POST /v1/machines"), requests);
        assertEquals("NOT_CREATED", run.getAction(InstaboxRunAction.class).getCleanup());
        assertEquals("", cloud.getProvisioningProblem());
        assertEquals(1, cloud.provision(cloudState("fixture-linux"), 1).size());
    }

    @Test
    public void preparationFailureWithoutCancellationBlocksTheProfile() throws Exception {
        commandExitCode = 1;
        launchUntil("POST " + MACHINE + "/exec");
        finishLaunch();
        assertTrue(cloud.getProvisioningProblem().contains("initialization command failed"));
        assertTrue(cloud.provision(cloudState("fixture-linux"), 1).isEmpty());
        await("The failed machine was not deleted", () -> jenkins.jenkins.getNode(agent.getNodeName()) == null);
        assertEquals(1, count("DELETE " + MACHINE));
        if (run.isBuilding()) run.doStop();
        jenkins.waitForCompletion(run);
    }

    @Test
    public void lateInitializationSuccessDoesNotStartAnotherCommandAfterCancellation() throws Exception {
        cancelDuring("POST " + MACHINE + "/exec");
        finishLaunch();
        assertDeletedWithoutBlamingTheProfile();
        assertEquals(1, count("POST " + MACHINE + "/exec"));
        assertEquals(0, count("PUT " + MACHINE + "/files"));
    }

    @Test
    public void cancelingPreparationDoesNotBlockTheProfileAsMisconfigured() throws Exception {
        commandExitCode = 137; // Deleting the machine kills its running command.
        cancelDuring("POST " + MACHINE + "/exec");
        await("Cleanup waited for the canceled command", () -> deletionRequested);
        // Let the response arrive after the original deadline without waiting for the real timeout.
        var createdAt = InstaboxAgent.class.getDeclaredField("createdAt");
        createdAt.setAccessible(true);
        createdAt.setLong(agent, 0);
        assertTrue(agent.provisioningDeadline() < System.currentTimeMillis());
        finishLaunch();
        assertDeletedWithoutBlamingTheProfile();
        assertEquals(0, count("PUT " + MACHINE + "/files"));
    }

    @Test
    public void failedTokenRevocationPreservesTheLaunchFailure() throws Exception {
        cancelDuring("POST " + MACHINE + "/ssh-tokens");
        var launch = computer.connect(false); // Observe the in-flight launch.
        finishLaunch();
        assertDeletedWithoutBlamingTheProfile();
        assertEquals(1, count("DELETE " + MACHINE + "/ssh-tokens/" + TOKEN));
        var failure =
                assertThrows(java.util.concurrent.ExecutionException.class, () -> launch.get(10, TimeUnit.SECONDS));
        assertEquals("InstaBox agent launch failed", failure.getCause().getMessage());
        assertTrue(java.util.Arrays.stream(failure.getCause().getSuppressed())
                .anyMatch(error -> error instanceof InstaboxClient.ApiException api && api.statusCode() == 500));
    }

    @Test
    public void cancelingAnUploadIssuesNoSshTokenAndRestartFinishesTheSameDeletion() throws Exception {
        deletionState = "running";
        cancelDuring("PUT " + MACHINE + "/files");
        await("Cleanup did not check the deletion", () -> count("GET /v1/operations/" + DELETE) > 0);
        finishLaunch();
        assertEquals(0, count("POST " + MACHINE + "/ssh-tokens"));
        assertSame(agent, jenkins.jenkins.getNode(agent.getNodeName()));
        assertEquals("", cloud.getProvisioningProblem());

        jenkins.jenkins.save();
        jenkins.jenkins.reload();
        cloud = (InstaboxCloud) jenkins.jenkins.getCloud("fixture-cloud");
        run = jenkins.jenkins
                .getItemByFullName("fixture-cancel", WorkflowJob.class)
                .getLastBuild();
        agent = (InstaboxAgent) jenkins.jenkins.getNode(agent.getNodeName());
        assertTrue(agent.isRetiring());
        assertEquals("PENDING", run.getAction(InstaboxRunAction.class).getCleanup());
        deletionState = "succeeded";
        var retention = (InstaboxRetention) agent.getRetentionStrategy();
        computer = (SlaveComputer) agent.toComputer();
        // Jenkins can already be running this check after the reload. Repeat it instead of waiting a minute.
        await("The restarted controller did not finish cleanup", () -> {
            retention.check(computer);
            return jenkins.jenkins.getNode(agent.getNodeName()) == null;
        });
        assertDeletedWithoutBlamingTheProfile();
    }
}
