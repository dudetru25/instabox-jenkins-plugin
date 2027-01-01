package io.jenkins.plugins.instabox;

import static io.jenkins.plugins.instabox.InstaboxValidation.*;

import hudson.Extension;
import hudson.model.Describable;
import hudson.model.Descriptor;
import hudson.model.Label;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Administrator-owned machine and launch settings. Labels describe actual worker capabilities. */
public final class InstaboxProfile implements Describable<InstaboxProfile> {
    private final String name;
    private final String labels;
    private final String template;
    private final int vcpus;
    private final int memoryMiB;
    private final String remoteFs;
    private final String tempDirectory;
    private final String javaExecutable;
    private final String initializationCommand;
    private final int maxAgents;
    private final int maxRunMinutes;
    private final int provisioningTimeoutMinutes;
    private final int bootstrapTimeoutSeconds;
    private int resizeDiskGiB;
    private boolean macPerMinute;

    @DataBoundConstructor
    public InstaboxProfile(
            String name,
            String labels,
            String template,
            int vcpus,
            int memoryMiB,
            String remoteFs,
            String tempDirectory,
            String javaExecutable,
            String initializationCommand,
            int maxAgents,
            int maxRunMinutes,
            int provisioningTimeoutMinutes,
            int bootstrapTimeoutSeconds) {
        this.name = required(name, "profile name");
        if (!this.name.matches("[A-Za-z0-9_.-]{1,64}")) throw new IllegalArgumentException("Invalid profile name");
        this.labels = required(labels, "profile labels");
        String[] atoms = this.labels.split("\\s+");
        if (Arrays.stream(atoms).anyMatch(atom -> !atom.matches("[A-Za-z0-9_.-]+"))
                || new HashSet<>(Arrays.asList(atoms)).size() != atoms.length) {
            throw new IllegalArgumentException("Use distinct label atoms separated by spaces");
        }
        this.template = validateTemplate(template);
        validateSize(vcpus, memoryMiB);
        this.vcpus = vcpus;
        this.memoryMiB = memoryMiB;
        if (InstaboxWindows.matches(this.template)) {
            InstaboxWindows.validateSize(vcpus, memoryMiB);
            if (Arrays.stream(atoms)
                    .anyMatch(atom -> atom.matches("(?i)(?:.*[_.-])?(desktop|interactive)(?:[_.-].*)?"))) {
                throw new IllegalArgumentException("Windows SSH workers support headless tasks only");
            }
            this.remoteFs = InstaboxWindows.path(remoteFs);
            this.tempDirectory = InstaboxWindows.path(tempDirectory);
            this.javaExecutable = InstaboxWindows.javaPath(javaExecutable);
        } else {
            this.remoteFs = validatePath(remoteFs);
            this.tempDirectory = validatePath(tempDirectory);
            this.javaExecutable = required(javaExecutable, "Java executable");
            if (!this.javaExecutable.equals("java")) validatePath(this.javaExecutable);
        }
        this.initializationCommand = required(initializationCommand, "initialization command");
        this.maxAgents = range(maxAgents, 0, MAX_AGENTS, "profile agent limit");
        this.maxRunMinutes = validateRuntime(maxRunMinutes);
        this.provisioningTimeoutMinutes =
                range(provisioningTimeoutMinutes, 1, MAX_PROVISIONING_MINUTES, "provisioning timeout");
        this.bootstrapTimeoutSeconds = range(bootstrapTimeoutSeconds, 1, MAX_COMMAND_SECONDS, "bootstrap timeout");
    }

    public String getName() {
        return name;
    }

    public String getLabels() {
        return labels;
    }

    public String getTemplate() {
        return template;
    }

    public int getVcpus() {
        return vcpus;
    }

    public int getMemoryMiB() {
        return memoryMiB;
    }

    public String getRemoteFs() {
        return remoteFs;
    }

    public String getTempDirectory() {
        return tempDirectory;
    }

    public String getJavaExecutable() {
        return javaExecutable;
    }

    public String getInitializationCommand() {
        return initializationCommand;
    }

    public int getMaxAgents() {
        return maxAgents;
    }

    public int getMaxRunMinutes() {
        return maxRunMinutes;
    }

    public int getProvisioningTimeoutMinutes() {
        return provisioningTimeoutMinutes;
    }

    public int getBootstrapTimeoutSeconds() {
        return bootstrapTimeoutSeconds;
    }

    public int getResizeDiskGiB() {
        return resizeDiskGiB;
    }

    @DataBoundSetter
    public void setResizeDiskGiB(int value) {
        if (value != 0 && macTemplate(template)) throw new IllegalArgumentException("Mac agents use the template disk");
        if (value != 0 && InstaboxWindows.matches(template)) {
            throw new IllegalArgumentException("Windows agents cannot resize a running disk");
        }
        resizeDiskGiB = validatedDiskGiB(value);
    }

    private static int validatedDiskGiB(int value) {
        return value == 0 ? 0 : range(value, INCLUDED_DISK_GIB + 1, MAX_DISK_GIB, "resized disk");
    }

    Set<String> labelAtoms() {
        return Set.of(labels.split("\\s+"));
    }

    static boolean macTemplate(String template) {
        return template.equals("macos") || template.startsWith("macos@");
    }

    public boolean isMacPerMinute() {
        return macPerMinute;
    }

    @DataBoundSetter
    public void setMacPerMinute(boolean value) {
        if (value && !macTemplate(template))
            throw new IllegalArgumentException("Per-minute billing requires the macOS template");
        macPerMinute = value;
    }

    private boolean usesMacRunner() {
        return template.matches("(?:instabox-)?macos(?:-large)?(?:@.*)?")
                || labelAtoms().stream().anyMatch(atom -> atom.matches("(?i)(?:instabox-)?macos(?:-large)?"));
    }

    boolean supportsNativeAgent() {
        if (macPerMinute)
            return macTemplate(template)
                    && labelAtoms().size() == 1
                    && resizeDiskGiB == 0
                    && vcpus == 0
                    && memoryMiB == 0;
        return !usesMacRunner() && !(resizeDiskGiB != 0 && InstaboxWindows.matches(template));
    }

    void requireNativeAgent() {
        if (!supportsNativeAgent()) {
            throw new IllegalArgumentException(
                    "Mac reservations require per-minute billing and the default size. Only Linux supports disk resizing");
        }
    }

    boolean matches(Label requested) {
        return requested != null
                && (macPerMinute ? labels.equals(requested.getName()) : requested.matches(Label.parse(labels)));
    }

    private Object readResolve() {
        var restored = new InstaboxProfile(
                name,
                labels,
                template,
                vcpus,
                memoryMiB,
                remoteFs,
                tempDirectory,
                javaExecutable,
                initializationCommand,
                maxAgents,
                maxRunMinutes,
                provisioningTimeoutMinutes,
                bootstrapTimeoutSeconds);
        restored.resizeDiskGiB = validatedDiskGiB(resizeDiskGiB);
        restored.macPerMinute = macPerMinute;
        return restored;
    }

    @Extension
    public static final class DescriptorImpl extends Descriptor<InstaboxProfile> {
        @Override
        public String getDisplayName() {
            return "Machine profile";
        }
    }
}
