package io.jenkins.plugins.instabox;

import hudson.Extension;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import jenkins.util.Timer;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.DataBoundConstructor;

/** Allocates the admitted configuration without an executor or sandbox approvals. */
public final class InstaboxAllocateStep extends Step {
    @DataBoundConstructor
    public InstaboxAllocateStep() {}

    @Override
    public StepExecution start(StepContext context) {
        return new Execution(context);
    }

    private static final class Execution extends StepExecution {
        private static final long serialVersionUID = 1L;
        private volatile boolean stopped;
        private boolean waitingLogged;
        private transient ScheduledFuture<?> pending;

        Execution(StepContext context) {
            super(context);
        }

        @Override
        public boolean start() {
            schedule(0);
            return false;
        }

        @Override
        public void onResume() {
            schedule(0);
        }

        private synchronized void schedule(long seconds) {
            if (!stopped) pending = Timer.get().schedule(this::allocate, seconds, TimeUnit.SECONDS);
        }

        private void allocate() {
            if (stopped) return;
            try {
                Run<?, ?> run = getContext().get(Run.class);
                var actions = run == null
                        ? java.util.List.<InstaboxBuildConfiguration>of()
                        : run.getActions(InstaboxBuildConfiguration.class);
                if (actions.size() != 1)
                    throw new IOException("A single trusted InstaBox build configuration is required");
                String node = actions.getFirst().allocate(run);
                if (stopped) actions.getFirst().retire(run);
                else getContext().onSuccess(node);
            } catch (InstaboxCloud.CapacityUnavailableException capacity) {
                if (!waitingLogged) {
                    waitingLogged = true;
                    try {
                        getContext().get(TaskListener.class).getLogger().println("Waiting for InstaBox cloud capacity");
                    } catch (IOException | InterruptedException failure) {
                        getContext().onFailure(failure);
                        return;
                    }
                }
                schedule(1);
            } catch (Exception failure) {
                if (!stopped) getContext().onFailure(failure);
            }
        }

        @Override
        public void stop(Throwable cause) throws Exception {
            synchronized (this) {
                stopped = true;
                if (pending != null) pending.cancel(false);
            }
            Run<?, ?> run = getContext().get(Run.class);
            if (run != null) {
                for (var action : run.getActions(InstaboxBuildConfiguration.class)) action.retire(run);
            }
            getContext().onFailure(cause);
        }
    }

    @Extension
    public static final class DescriptorImpl extends StepDescriptor {
        @Override
        public String getFunctionName() {
            return "instaboxAllocate";
        }

        @Override
        public String getDisplayName() {
            return "Allocate the admitted InstaBox machine";
        }

        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            return Set.of(Run.class, TaskListener.class);
        }
    }
}
