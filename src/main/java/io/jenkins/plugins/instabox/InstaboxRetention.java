package io.jenkins.plugins.instabox;

import hudson.model.Executor;
import hudson.model.ExecutorListener;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.slaves.RetentionStrategy;
import hudson.slaves.SlaveComputer;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/** One build per node; failed cleanup remains visible and is retried. */
public final class InstaboxRetention extends RetentionStrategy<SlaveComputer> implements ExecutorListener {
    private static final Logger LOGGER = Logger.getLogger(InstaboxRetention.class.getName());
    private transient AtomicBoolean cleaning;

    @Override
    public void start(SlaveComputer computer) {
        if (computer.getNode() instanceof InstaboxAgent agent && (agent.isRetiring() || agent.isUsed())) {
            computer.setAcceptingTasks(false);
            return;
        }
        computer.connect(false);
    }

    @Override
    public long check(SlaveComputer computer) {
        if (!(computer.getNode() instanceof InstaboxAgent agent)) return 1;
        long now = System.currentTimeMillis();
        if (agent.isRetiring()) {
            retire(computer, agent);
        } else if (agent.runtimeExpired(now)) {
            failed(computer, agent, "Agent runtime expired");
        } else if (computer.isIdle()
                && computer.isOnline()
                && agent.idleExpired(computer.getIdleStartMilliseconds(), now)) {
            failed(computer, agent, "Agent idle timeout");
        } else if (computer.getChannel() == null) {
            if (agent.isUsed()) failed(computer, agent, "Agent connection lost");
            else if (now >= agent.provisioningDeadline()) failed(computer, agent, "Agent provisioning timeout");
            else if (!computer.isConnecting() && agent.canRetryLaunch()) computer.connect(false);
        }
        return 1;
    }

    void failed(SlaveComputer computer, InstaboxAgent agent, String reason) {
        try {
            agent.problem(reason);
        } catch (IOException error) {
            LOGGER.warning("Cannot persist failure for " + agent.getNodeName());
        }
        retire(computer, agent);
    }

    synchronized void retire(SlaveComputer computer, InstaboxAgent agent) {
        if (cleaning == null) cleaning = new AtomicBoolean();
        if (!cleaning.compareAndSet(false, true)) return;
        computer.setAcceptingTasks(false);
        try {
            agent.requestRetirement();
        } catch (IOException error) {
            LOGGER.warning("Cannot persist retirement for " + agent.getNodeName());
        }
        hudson.model.Computer.threadPoolForRemoting.execute(() -> {
            try {
                agent.terminate();
            } catch (IOException error) {
                LOGGER.warning("InstaBox cleanup incomplete for " + agent.getNodeName());
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } finally {
                cleaning.set(false);
            }
        });
    }

    @Override
    public void taskAccepted(Executor executor, Queue.Task task) {
        if (executor.getOwner() instanceof SlaveComputer computer
                && computer.getNode() instanceof InstaboxAgent agent) {
            if (!agent.canAcceptTask(task)) {
                executor.interrupt();
                return;
            }
            computer.setAcceptingTasks(false);
            try {
                agent.markUsed();
                var owner =
                        executor.getCurrentExecutable() instanceof Run<?, ?> build ? build : task.getOwnerExecutable();
                if (owner instanceof Run<?, ?> run) agent.bindOwner(run, null);
            } catch (IOException error) {
                executor.interrupt();
                failed(computer, agent, "Cannot persist assigned build");
            }
        }
    }

    @Override
    public void taskCompleted(Executor executor, Queue.Task task, long durationMS) {
        complete(executor, task, false);
    }

    private void complete(Executor executor, Queue.Task task, boolean failed) {
        if (executor.getOwner() instanceof SlaveComputer computer
                && computer.getNode() instanceof InstaboxAgent agent
                && agent.ownsTask(task, executor.getCurrentExecutable())) {
            try {
                agent.finishTask(failed);
            } catch (IOException error) {
                LOGGER.warning("Cannot persist task outcome for " + agent.getNodeName());
            }
            retire(computer, agent);
        }
    }

    @Override
    public void taskCompletedWithProblems(Executor executor, Queue.Task task, long durationMS, Throwable problems) {
        complete(executor, task, true);
    }
}
