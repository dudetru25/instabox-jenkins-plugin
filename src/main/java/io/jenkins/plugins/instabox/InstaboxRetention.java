package io.jenkins.plugins.instabox;

import hudson.model.Executor;
import hudson.model.ExecutorListener;
import hudson.model.Queue;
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
        if (computer.getNode() instanceof InstaboxAgent agent && agent.isUsed()) computer.setAcceptingTasks(false);
        computer.connect(false);
    }

    @Override
    public long check(SlaveComputer computer) {
        if (!(computer.getNode() instanceof InstaboxAgent agent)) return 1;
        if (agent.isRetiring()
                || agent.runtimeExpired(System.currentTimeMillis())
                || (computer.isIdle()
                        && computer.isOnline()
                        && computer.getIdleStartMilliseconds() < System.currentTimeMillis() - 60_000)
                || (computer.isOffline()
                        && !computer.isConnecting()
                        && !agent.isUsed()
                        && System.currentTimeMillis() >= agent.provisioningDeadline())) {
            retire(computer, agent);
        } else if (computer.isOffline() && !computer.isConnecting() && (agent.isUsed() || agent.canRetryLaunch())) {
            computer.connect(false);
        }
        return 1;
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
            } catch (IOException error) {
                executor.interrupt();
                LOGGER.warning("Cannot persist single-use state for " + agent.getNodeName());
            }
        }
    }

    @Override
    public void taskStarted(Executor executor, Queue.Task task) {}

    @Override
    public void taskCompleted(Executor executor, Queue.Task task, long durationMS) {
        if (executor.getOwner() instanceof SlaveComputer computer
                && computer.getNode() instanceof InstaboxAgent agent
                && agent.canAcceptTask(task)) {
            retire(computer, agent);
        }
    }

    @Override
    public void taskCompletedWithProblems(Executor executor, Queue.Task task, long durationMS, Throwable problems) {
        taskCompleted(executor, task, durationMS);
    }
}
