package io.jenkins.plugins.instabox;

import java.net.URI;
import java.util.Arrays;

/** Shared API and launch validation, independent of Jenkins configuration binding. */
final class InstaboxValidation {
    static final int MAX_AGENTS = 50;
    static final int INCLUDED_DISK_GIB = 20;
    static final int MAX_DISK_GIB = 1024;
    static final int MAX_COMMAND_SECONDS = 600;
    static final int MAX_PROVISIONING_MINUTES = 60;

    private InstaboxValidation() {}

    static String required(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + name);
        return value.trim();
    }

    static int range(int value, int min, int max, String name) {
        if (value < min || value > max) throw new IllegalArgumentException("Invalid " + name);
        return value;
    }

    static String validateTemplate(String value) {
        String template = required(value, "template");
        if (!template.matches("[a-z0-9][a-z0-9._-]*(?:@[a-zA-Z0-9._-]+)?") || template.length() > 128) {
            throw new IllegalArgumentException("Invalid template reference");
        }
        return template;
    }

    static void validateSize(int vcpus, int memoryMiB) {
        if (vcpus == 0 && memoryMiB == 0) return;
        validateExplicitSize(vcpus, memoryMiB);
    }

    /** Snapshot requests must specify both values even when a template could use defaults. */
    static void validateExplicitSize(int vcpus, int memoryMiB) {
        range(vcpus, 1, 32, "CPU count");
        range(memoryMiB, 1024, 65536, "memory");
    }

    static int validateRuntime(int minutes) {
        return range(minutes, 5, 120, "runtime limit");
    }

    static String validatePath(String value) {
        String path = required(value, "absolute remote path");
        if (!path.matches("/(?:[A-Za-z0-9_.-]+/)+[A-Za-z0-9_.-]+")
                || Arrays.stream(path.substring(1).split("/"))
                        .anyMatch(part -> part.equals(".") || part.equals(".."))) {
            throw new IllegalArgumentException("Use a dedicated absolute POSIX path without traversal or shell syntax");
        }
        return path;
    }

    static String validateEndpoint(String value) {
        String endpoint = required(value, "API endpoint");
        URI uri = URI.create(endpoint);
        if (!"https".equals(uri.getScheme())
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || uri.getPort() == 0
                || uri.getPort() > 65535
                || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
            throw new IllegalArgumentException("InstaBox endpoint must be an HTTPS origin");
        }
        return endpoint;
    }
}
