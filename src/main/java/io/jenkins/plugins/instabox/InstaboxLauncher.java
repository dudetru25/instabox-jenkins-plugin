package io.jenkins.plugins.instabox;

import com.trilead.ssh2.Connection;
import com.trilead.ssh2.Session;
import hudson.model.Slave;
import hudson.model.TaskListener;
import hudson.slaves.ComputerLauncher;
import hudson.slaves.SlaveComputer;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

public final class InstaboxLauncher extends ComputerLauncher {
    private transient Connection connection;

    @Override
    public synchronized void launch(SlaveComputer computer, TaskListener listener)
            throws IOException, InterruptedException {
        if (!(computer.getNode() instanceof InstaboxAgent agent)) throw new IOException("Missing InstaBox node");
        if (!agent.canRetryLaunch()) return;
        InstaboxClient client;
        try {
            client = agent.client();
        } catch (IOException unavailable) {
            agent.problem("Provider credential unavailable");
            throw unavailable;
        }
        try (var attempt = new LaunchAttempt(client, agent)) {
            launch(computer, listener, attempt);
        }
    }

    /** Resource cleanup preserves the launch failure if token revocation also fails. */
    private final class LaunchAttempt implements AutoCloseable {
        private final InstaboxClient client;
        private final InstaboxAgent agent;
        private InstaboxClient.SshToken token;
        private boolean connected;

        LaunchAttempt(InstaboxClient client, InstaboxAgent agent) {
            this.client = client;
            this.agent = agent;
        }

        @Override
        public void close() throws IOException, InterruptedException {
            if (connected) return;
            if (connection != null) {
                connection.close();
                connection = null;
            }
            if (token != null) client.revokeToken(agent.getMachineId(), token.tokenId());
        }
    }

    private void launch(SlaveComputer computer, TaskListener listener, LaunchAttempt attempt)
            throws IOException, InterruptedException {
        var client = attempt.client;
        var agent = attempt.agent;
        boolean provisioning = true;
        String stage = "machine creation";
        try {
            if (agent.isWindows() && agent.getResizeDiskGiB() > InstaboxValidation.INCLUDED_DISK_GIB) {
                throw new IOException("Windows agents cannot resize a running disk");
            }
            var machine = agent.ensureMachine(client);
            stage = "machine readiness";
            while (!machine.ready()) {
                if (System.currentTimeMillis() >= agent.provisioningDeadline())
                    throw new IOException("Machine readiness deadline expired");
                agent.checkNotRetiring();
                TimeUnit.SECONDS.sleep(2);
                machine = client.get(machine.id()).orElseThrow(() -> new IOException("Owned machine disappeared"));
                if (!agent.getMachineName().equals(machine.name())) throw new IOException("Machine ownership mismatch");
            }
            agent.checkNotRetiring();
            provisioning = false;
            if (!agent.isPrepared()) {
                listener.getLogger().println("Preparing owned InstaBox machine");
                if (!agent.isWindows() && agent.getResizeDiskGiB() > 0) {
                    stage = "disk resize";
                    client.resizeDisk(machine.id(), agent.getResizeDiskGiB());
                }
                agent.checkNotRetiring();
                stage = "initialization command";
                String command = agent.initializationCommand();
                if (agent.isWindows()) command = InstaboxWindows.initialize(command);
                if (agent.isMac()) command = "test \"$(uname -s)\" = Darwin || exit 1\n" + command;
                client.execute(machine.id(), command, agent.bootstrapTimeoutSeconds());
                agent.checkNotRetiring();
                stage = "agent directory";
                client.execute(machine.id(), prepareCommand(agent), 30);
                stage = "agent upload";
                byte[] jar = new Slave.JnlpJar("agent.jar").readFully();
                agent.checkNotRetiring();
                if (agent.isWindows()) {
                    InstaboxWindows.upload(client, machine.id(), agent.agentDirectory(), jar);
                } else {
                    client.upload(machine.id(), agent.agentDirectory() + "/agent.jar", jar);
                }
                agent.markPrepared();
            }
            agent.checkNotRetiring();
            stage = "SSH token";
            var token = client.sshToken(machine.id());
            attempt.token = token;
            agent.checkNotRetiring();
            String expected = token.hostKeyFingerprint();
            stage = "SSH connection";
            connection = new Connection(token.host(), token.port());
            connection.connect((host, port, algorithm, key) -> verifyHostKey(expected, key), 30_000, 30_000);
            if (!connection.authenticateWithNone(token.token()))
                throw new IOException("SSH gateway rejected authentication");
            stage = "agent channel";
            Session session = connection.openSession();
            agent.checkNotRetiring();
            session.execCommand(launchCommand(agent));
            session.pipeStderr(new java.io.FilterOutputStream(listener.getLogger()) {
                @Override
                public void close() throws IOException {
                    flush();
                }
            });
            // Clear a recovered launch error before setChannel can hand the executor to a waiting build.
            agent.markConnected();
            computer.setChannel(session.getStdout(), session.getStdin(), listener.getLogger(), null);
            var cloud = jenkins.model.Jenkins.get().getCloud(agent.getCloudName());
            if (cloud instanceof InstaboxCloud instabox) instabox.clearFailure(agent.getProfileName());
            attempt.connected = true;
            listener.getLogger().println("InstaBox agent connected");
        } catch (IOException error) {
            // Transport errors can contain authentication data. Keep them off the build log.
            String failure = error instanceof InstaboxClient.ApiException api
                    ? "HTTP " + api.statusCode()
                    : error.getClass().getSimpleName();
            listener.error("InstaBox agent launch failed during " + stage + " (" + failure
                    + "); retaining ownership until cleanup completes");
            agent.problem(stage + " (" + failure + ")");
            if (provisioning && agent.deferLaunchFailure(error)) {
                listener.getLogger().println("Provisioning identity retained; retry delayed for one minute");
                return;
            }
            var cloud = jenkins.model.Jenkins.get().getCloud(agent.getCloudName());
            if (!agent.launchCanceled() && cloud instanceof InstaboxCloud instabox) {
                if (error instanceof InstaboxClient.PreparationFailedException) {
                    instabox.recordConfigurationFailure(agent, stage);
                } else {
                    instabox.recordLaunchFailure(agent.getProfileName(), stage + " (" + failure + ")");
                }
            }
            agent.terminate();
            throw new IOException("InstaBox agent launch failed");
        } catch (InterruptedException interrupted) {
            agent.problem("Launch interrupted during " + stage);
            agent.requestRetirement();
            throw interrupted;
        }
    }

    static String prepareCommand(InstaboxAgent agent) {
        String directory = agent.agentDirectory();
        if (agent.isWindows()) {
            return InstaboxWindows.prepare(directory, agent.tempDirectory(), agent.javaExecutable());
        }
        String temporary = InstaboxValidation.validatePath(agent.tempDirectory());
        return "mkdir -p '" + directory + "' '" + temporary + "' && chmod 700 '" + directory + "' '" + temporary + "'";
    }

    static String launchCommand(InstaboxAgent agent) {
        String directory = agent.agentDirectory();
        if (agent.isWindows()) {
            return InstaboxWindows.launch(
                    agent.getNodeName(), directory, agent.tempDirectory(), agent.javaExecutable());
        }
        String temporary = InstaboxValidation.validatePath(agent.tempDirectory());
        String java = agent.javaExecutable();
        if (!"java".equals(java)) InstaboxValidation.validatePath(java);
        return "cd '" + directory + "' && export TMPDIR='" + temporary + "' && exec '" + java + "' -Djava.io.tmpdir='"
                + temporary + "' -jar agent.jar -workDir '" + directory + "'";
    }

    static boolean verifyHostKey(String expected, byte[] key) throws IOException {
        try {
            String fingerprint = "SHA256:"
                    + Base64.getEncoder()
                            .withoutPadding()
                            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key));
            return fingerprint.equals(expected) || (fingerprint + "=").equals(expected);
        } catch (NoSuchAlgorithmException error) {
            throw new IOException("SHA-256 unavailable", error);
        }
    }

    @Override
    public synchronized void afterDisconnect(SlaveComputer computer, TaskListener listener) {
        if (connection != null) {
            connection.close();
            connection = null;
        }
        if (computer.getNode() instanceof InstaboxAgent agent
                && agent.isUsed()
                && !agent.isRetiring()
                && agent.getRetentionStrategy() instanceof InstaboxRetention retention) {
            retention.failed(computer, agent, "Agent connection lost");
        }
    }
}
