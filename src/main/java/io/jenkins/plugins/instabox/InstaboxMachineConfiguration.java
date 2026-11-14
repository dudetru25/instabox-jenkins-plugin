package io.jenkins.plugins.instabox;

import java.io.Serializable;
import java.util.Map;
import java.util.Set;

/** Nonsecret per-request machine settings, supplied by trusted Jenkins admission. */
public final class InstaboxMachineConfiguration implements Serializable {
    private static final long serialVersionUID = 1L;
    private final int schemaVersion;
    private final String snapshotId;
    private final int vcpus;
    private final int memoryMiB;
    private final int diskGiB;

    private InstaboxMachineConfiguration(int schemaVersion, String snapshotId, int vcpus, int memoryMiB, int diskGiB) {
        if (schemaVersion != 1) throw new IllegalArgumentException("Unsupported machine configuration version");
        if (snapshotId == null || !snapshotId.matches("sn_[a-z0-9]{26}")) {
            throw new IllegalArgumentException("A pinned snapshot ID is required");
        }
        if (vcpus < 1 || vcpus > 32 || memoryMiB < 1024 || memoryMiB > 65536 || diskGiB < 20 || diskGiB > 1024) {
            throw new IllegalArgumentException("Machine CPU, memory or storage is out of range");
        }
        this.schemaVersion = schemaVersion;
        this.snapshotId = snapshotId;
        this.vcpus = vcpus;
        this.memoryMiB = memoryMiB;
        this.diskGiB = diskGiB;
    }

    public static InstaboxMachineConfiguration fromMap(Map<String, ?> value) {
        if (value == null
                || !value.keySet().equals(Set.of("schemaVersion", "snapshotId", "vcpus", "memoryMiB", "diskGiB"))
                || !(value.get("snapshotId") instanceof String snapshotId)) {
            throw new IllegalArgumentException(
                    "Machine configuration requires exactly version, snapshot, CPU, memory and storage");
        }
        return new InstaboxMachineConfiguration(
                integer(value, "schemaVersion"),
                snapshotId,
                integer(value, "vcpus"),
                integer(value, "memoryMiB"),
                integer(value, "diskGiB"));
    }

    private static int integer(Map<String, ?> value, String field) {
        Object raw = value.get(field);
        // Groovy and JSON callers may represent an integral value as either type.
        if (raw instanceof Integer number) return number;
        if (raw instanceof Long number && number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE)
            return number.intValue();
        throw new IllegalArgumentException("Machine configuration requires an integer for " + field);
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public String getSnapshotId() {
        return snapshotId;
    }

    public int getVcpus() {
        return vcpus;
    }

    public int getMemoryMiB() {
        return memoryMiB;
    }

    public int getDiskGiB() {
        return diskGiB;
    }

    Map<String, Object> toMap() {
        return Map.of(
                "schemaVersion",
                schemaVersion,
                "snapshotId",
                snapshotId,
                "vcpus",
                vcpus,
                "memoryMiB",
                memoryMiB,
                "diskGiB",
                diskGiB);
    }

    boolean matches(InstaboxMachineConfiguration other) {
        return other != null
                && schemaVersion == other.schemaVersion
                && snapshotId.equals(other.snapshotId)
                && vcpus == other.vcpus
                && memoryMiB == other.memoryMiB
                && diskGiB == other.diskGiB;
    }

    private Object readResolve() {
        return new InstaboxMachineConfiguration(schemaVersion, snapshotId, vcpus, memoryMiB, diskGiB);
    }
}
