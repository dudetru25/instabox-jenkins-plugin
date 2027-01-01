package io.jenkins.plugins.instabox;

import hudson.Extension;
import hudson.ExtensionList;
import hudson.PluginWrapper;
import hudson.ProxyConfiguration;
import hudson.model.AdministrativeMonitor;
import hudson.model.AsyncPeriodicWork;
import hudson.model.DownloadService;
import hudson.model.TaskListener;
import hudson.model.UpdateSite;
import hudson.util.VersionNumber;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONException;
import net.sf.json.JSONObject;

/** GitHub releases are independent of the Jenkins update catalog. Never fetch assets or install updates. */
@Extension
public final class InstaboxUpdateMonitor extends AdministrativeMonitor {
    private volatile String availableVersion;

    @Override
    public String getDisplayName() {
        return "InstaBox plugin updates";
    }

    @Override
    public boolean isActivated() {
        return availableVersion != null;
    }

    public String getAvailableVersion() {
        return availableVersion;
    }

    private static PluginWrapper plugin() {
        return Jenkins.get().getPluginManager().getPlugin("instabox");
    }

    public String getInstalledVersion() {
        // The HPI appends the source commit in parentheses to Plugin-Version.
        return plugin().getVersion().split(" ", 2)[0];
    }

    public String getRepository() {
        return plugin().getManifest().getMainAttributes().getValue("Url");
    }

    void check(HttpClient http) throws IOException, InterruptedException {
        availableVersion = null;
        String repository = getRepository();
        if (repository == null || !repository.matches("https://github[.]com/[A-Za-z0-9-]+/instabox-jenkins-plugin")) {
            throw new IOException("Invalid InstaBox release repository");
        }
        URI latest = URI.create(
                "https://api.github.com/repos" + URI.create(repository).getPath() + "/releases/latest");
        var request = ProxyConfiguration.newHttpRequestBuilder(latest)
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/vnd.github+json")
                .build();
        var response = http.send(request, info -> new InstaboxClient.LimitedBody());
        if (response.statusCode() != 200) {
            throw new IOException("InstaBox update check failed (HTTP " + response.statusCode() + ")");
        }
        String version = releaseVersion(response.body());
        String installed = getInstalledVersion();
        if (!installed.matches("[0-9]+[.][0-9]+[.][0-9]+(-SNAPSHOT)?")) {
            throw new IOException("Unrecognized installed InstaBox version");
        }
        if (new VersionNumber(version).isNewerThan(new VersionNumber(installed))) {
            availableVersion = version;
        }
    }

    static String releaseVersion(byte[] body) throws IOException {
        JSONObject release;
        try {
            release = JSONObject.fromObject(new String(body, StandardCharsets.UTF_8));
        } catch (JSONException invalid) {
            throw new IOException("Invalid GitHub release response");
        }
        if (release.isNullObject()
                || !Boolean.FALSE.equals(release.get("draft"))
                || !Boolean.FALSE.equals(release.get("prerelease"))
                || !(release.get("tag_name") instanceof String tag)
                || !tag.matches("v[0-9]{1,9}[.][0-9]{1,9}[.][0-9]{1,9}")
                || !(release.get("assets") instanceof JSONArray assets)) {
            throw new IOException("Invalid InstaBox release metadata");
        }
        var required = new HashSet<>(Set.of("instabox.hpi", "instabox.hpi.sha256"));
        for (Object item : assets) {
            if (!(item instanceof JSONObject asset)
                    || !required.remove(asset.get("name"))
                    || !"uploaded".equals(asset.get("state"))
                    || !(asset.get("size") instanceof Integer size)
                    || size <= 0
                    || !(asset.get("digest") instanceof String digest)
                    || !digest.matches("sha256:[a-f0-9]{64}")) {
                throw new IOException("Invalid InstaBox release asset");
            }
        }
        if (!required.isEmpty()) throw new IOException("Missing InstaBox release asset");
        return tag.substring(1);
    }

    @Extension
    public static final class Check extends AsyncPeriodicWork {
        public Check() {
            super("InstaBox plugin update check");
        }

        @Override
        public long getInitialDelay() {
            return MIN;
        }

        @Override
        public long getRecurrencePeriod() {
            return DAY;
        }

        @Override
        protected void execute(TaskListener listener) throws IOException, InterruptedException {
            var monitor = ExtensionList.lookupSingleton(InstaboxUpdateMonitor.class);
            if (!monitor.isEnabled() || UpdateSite.neverUpdate || DownloadService.neverUpdate) return;
            try (var http = ProxyConfiguration.newHttpClientBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(10))
                    .build()) {
                monitor.check(http);
            }
        }
    }
}
