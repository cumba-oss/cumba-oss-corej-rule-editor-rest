package net.cumba.corej.editor.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The installation configuration under {@code editor.*} (PLAN-rule-editor §5.1.1): the one
 * repository this instance serves, the forge behind it, where the per-user workspaces live, the
 * retention sweep and the optional anonymous read mode. Values and their meaning are documented in
 * {@code application.yaml}.
 */
@ConfigurationProperties("editor")
public class EditorProperties
{

    /** {@code editor.forge.type}. */
    public enum ForgeType
    {
        GITEA, GITHUB
    }

    private final Repository repository = new Repository();

    private final Forge forge = new Forge();

    private String workspaceRoot = "./workspaces";

    private final Workspace workspace = new Workspace();

    private final Anonymous anonymous = new Anonymous();

    private final Cors cors = new Cors();

    private @Nullable String metadataStore;

    private final Run run = new Run();

    private final Limits limits = new Limits();

    private List<String> trustedProxies = List.of();

    private final Brand brand = new Brand();

    private final Store store = new Store();

    private final SharedStoreSettings sharedStore = new SharedStoreSettings();

    public Repository getRepository()
    {
        return repository;
    }


    public Brand getBrand()
    {
        return brand;
    }


    public Forge getForge()
    {
        return forge;
    }


    public void setWorkspaceRoot(String aWorkspaceRoot)
    {
        workspaceRoot = aWorkspaceRoot;
    }


    public Workspace getWorkspace()
    {
        return workspace;
    }


    public Anonymous getAnonymous()
    {
        return anonymous;
    }


    public Cors getCors()
    {
        return cors;
    }


    /**
     * {@code editor.metadata-store}: the metadata store file (PLAN-rule-editor §5.1.1). Blank means
     * the engine's own resolution, {@code CDISC_METADATA_STORE} then
     * {@code -Dcdisc.metadata.store}.
     */
    public @Nullable String getMetadataStore()
    {
        return metadataStore;
    }


    public void setMetadataStore(@Nullable String aMetadataStore)
    {
        metadataStore = aMetadataStore;
    }


    /** {@code editor.store.*}: how this instance seeds its metadata store. */
    public Store getStore()
    {
        return store;
    }


    /**
     * {@code editor.shared-store.*}: the one object store every reader shares, its refresh and the
     * read authorisation's re-probe. Not {@code editor.store.*}, which seeds the metadata store.
     */
    public SharedStoreSettings getSharedStore()
    {
        return sharedStore;
    }


    public Run getRun()
    {
        return run;
    }


    public Limits getLimits()
    {
        return limits;
    }


    /**
     * {@code editor.trusted-proxies}: the reverse proxies (addresses or CIDR blocks) whose
     * {@code X-Forwarded-For} is believed when a per-client limit keys a request (anonymous runs
     * and searches, logins — security review M4). Empty, the default: the TCP peer is the client,
     * so behind a proxy every client shares the proxy's key.
     */
    public List<String> getTrustedProxies()
    {
        return List.copyOf(trustedProxies);
    }


    public void setTrustedProxies(List<String> aTrustedProxies)
    {
        trustedProxies = List.copyOf(aTrustedProxies);
    }


    /** The workspace root as an absolute path. */
    public Path workspaceRootPath()
    {
        return Path.of(workspaceRoot).toAbsolutePath().normalize();
    }


    /**
     * The bound repository, parsed; fails loudly on a missing or malformed URL, and on a transport
     * the installation did not allow (security review L3: {@code https} only, unless
     * {@code allow-http} / {@code allow-file}).
     */
    public RepositoryCoordinates coordinates()
    {
        return RepositoryCoordinates.parse(repository.getUrl(), repository.isAllowHttp(),
                repository.isAllowFile());
    }


    /** The forge API base, checked like the repository URL (security review L3). */
    public String forgeApiUrl()
    {
        return RepositoryCoordinates.checkApiUrl(forge.getApiUrl(), repository.isAllowHttp());
    }

    /** {@code editor.repository.*}. */
    public static class Repository
    {

        private String url = "";

        private @Nullable String defaultBranch;

        private boolean allowHttp;

        private boolean allowFile;

        public String getUrl()
        {
            return url;
        }


        public void setUrl(String aUrl)
        {
            url = aUrl;
        }


        public void setDefaultBranch(@Nullable String aDefaultBranch)
        {
            defaultBranch = aDefaultBranch;
        }


        /** The configured default branch, absent when blank. */
        public Optional<String> configuredDefaultBranch()
        {
            String b = defaultBranch;
            return b == null || b.isBlank() ? Optional.empty() : Optional.of(b.strip());
        }


        /**
         * {@code editor.repository.allow-http}: a developer run against a forge without TLS may use
         * {@code http://} for the repository and the forge API. Off by default: the login token
         * travels in every git request.
         */
        public boolean isAllowHttp()
        {
            return allowHttp;
        }


        public void setAllowHttp(boolean aAllowHttp)
        {
            allowHttp = aAllowHttp;
        }


        /** {@code editor.repository.allow-file}: a {@code file://} repository — tests only. */
        public boolean isAllowFile()
        {
            return allowFile;
        }


        public void setAllowFile(boolean aAllowFile)
        {
            allowFile = aAllowFile;
        }
    }


    /** {@code editor.forge.*}. */
    public static class Forge
    {

        private ForgeType type = ForgeType.GITEA;

        private String apiUrl = "";

        public ForgeType getType()
        {
            return type;
        }


        public void setType(ForgeType aType)
        {
            type = aType;
        }


        public String getApiUrl()
        {
            return apiUrl;
        }


        public void setApiUrl(String aApiUrl)
        {
            apiUrl = aApiUrl;
        }
    }


    /** {@code editor.workspace.*}. */
    public static class Workspace
    {

        private Duration retentionClean = Duration.ofDays(1);

        private @Nullable Duration retentionWithWork;

        private @Nullable Integer retentionDays;

        private Duration retentionInterval = Duration.ofHours(6);

        private @Nullable String hooksDir;

        private Duration gitTimeout = Duration.ofSeconds(60);

        private int maxCount = 50;

        private long maxBytes;

        private Duration evictIdle = Duration.ofHours(1);

        /**
         * {@code editor.workspace.max-count}: the most author workspaces the server holds; 0 = no
         * limit. READ AT STARTUP — restart the service to change it (RO-Q3). At the limit a new
         * author's first save evicts the least recently used workspace that holds no work and whose
         * user is away, or is refused ({@code 503 WORKSPACE_CAPACITY}).
         */
        public int getMaxCount()
        {
            return maxCount;
        }


        public void setMaxCount(int aMaxCount)
        {
            if (aMaxCount < 0)
            {
                throw new IllegalArgumentException(
                        "editor.workspace.max-count must be 0 (no limit) or more, not "
                                + aMaxCount);
            }
            maxCount = aMaxCount;
        }


        /**
         * {@code editor.workspace.max-bytes}: the most bytes the author workspaces may take
         * together; 0 = no limit. READ AT STARTUP. The shared store and the transient run trees are
         * not counted.
         */
        public long getMaxBytes()
        {
            return maxBytes;
        }


        public void setMaxBytes(long aMaxBytes)
        {
            if (aMaxBytes < 0)
            {
                throw new IllegalArgumentException(
                        "editor.workspace.max-bytes must be 0 (no limit) or more, not "
                                + aMaxBytes);
            }
            maxBytes = aMaxBytes;
        }


        /**
         * {@code editor.workspace.evict-idle}: a workspace used within this time is never evicted
         * for another author. READ AT STARTUP.
         */
        public Duration getEvictIdle()
        {
            return evictIdle;
        }


        public void setEvictIdle(Duration aEvictIdle)
        {
            if (aEvictIdle.isNegative())
            {
                throw new IllegalArgumentException(
                        "editor.workspace.evict-idle must not be negative, not " + aEvictIdle);
            }
            evictIdle = aEvictIdle;
        }


        /**
         * {@code editor.workspace.retention-clean}: a workspace with nothing uncommitted and
         * nothing unpushed is deleted after this long without use (RO-Q4: one day); zero keeps such
         * workspaces. READ AT STARTUP. While the deprecated {@code editor.workspace.retention-days}
         * is still set, that value (in days) is this setting.
         */
        public Duration getRetentionClean()
        {
            Integer days = retentionDays;
            return days == null ? retentionClean : Duration.ofDays(days);
        }


        public void setRetentionClean(Duration aRetentionClean)
        {
            retentionClean = notNegative("retention-clean", aRetentionClean);
        }


        /**
         * {@code editor.workspace.retention-with-work}: READ AT STARTUP. A workspace with unsaved
         * (uncommitted or unpushed) work is deleted after this long without use; that work is lost
         * (RO-Q4, RO-Q5 (c): seven days when the key is not set). Zero never deletes work — and so
         * does an installation that still sets the deprecated
         * {@code editor.workspace.retention-days: 0}, which meant "never delete": an explicit
         * setting wins over the new default until this key is set itself.
         */
        public Duration getRetentionWithWork()
        {
            Duration configured = retentionWithWork;
            if (configured != null)
            {
                return configured;
            }
            Integer days = retentionDays;
            return days != null && days == 0 ? Duration.ZERO : Duration.ofDays(7);
        }


        public void setRetentionWithWork(Duration aRetentionWithWork)
        {
            retentionWithWork = notNegative("retention-with-work", aRetentionWithWork);
        }


        private static Duration notNegative(String aKey, Duration aValue)
        {
            if (aValue.isNegative())
            {
                throw new IllegalArgumentException(
                        "editor.workspace." + aKey + " must be 0 (off) or more, not " + aValue);
            }
            return aValue;
        }


        /**
         * {@code editor.workspace.retention-days}, DEPRECATED: the old name of
         * {@link #getRetentionClean() retention-clean}, in days, honoured for one release. Null
         * unless an installation still sets it; the start-up log then names the new key.
         */
        public @Nullable Integer getRetentionDays()
        {
            return retentionDays;
        }


        public void setRetentionDays(@Nullable Integer aRetentionDays)
        {
            if (aRetentionDays != null && aRetentionDays < 0)
            {
                throw new IllegalArgumentException("editor.workspace.retention-days must be 0 "
                        + "(off) or more, not " + aRetentionDays);
            }
            retentionDays = aRetentionDays;
        }


        public Duration getRetentionInterval()
        {
            return retentionInterval;
        }


        public void setRetentionInterval(Duration aRetentionInterval)
        {
            retentionInterval = aRetentionInterval;
        }


        /**
         * {@code editor.workspace.hooks-dir}: the EMPTY directory every clone's
         * {@code core.hooksPath} names (§5.8.3); blank = {@code <workspace-root>/.hooks-disabled}.
         * A container points it at a root-owned, read-only directory of the image (security review
         * L4), so the service user cannot plant a hook there either.
         */
        public @Nullable String getHooksDir()
        {
            return hooksDir;
        }


        public void setHooksDir(@Nullable String aHooksDir)
        {
            hooksDir = aHooksDir;
        }


        /**
         * {@code editor.workspace.git-timeout}: the transport timeout of every clone, fetch, push
         * and ls-remote (security review L11) — a remote that accepts and never answers no longer
         * parks a request thread (and the workspace lock) for ever.
         */
        public Duration getGitTimeout()
        {
            return gitTimeout;
        }


        public void setGitTimeout(Duration aGitTimeout)
        {
            gitTimeout = aGitTimeout;
        }
    }


    /**
     * {@code editor.cors.*} — the allow-list for the two-apps-on-sibling-subdomains shape
     * (PLAN-rule-editor §4.2). Empty, the default, means no cross-origin request is answered: the
     * bundled SPA and the reverse-proxy shape are same-origin. A cross-site origin cannot work (the
     * session cookie is {@code SameSite=Lax}) and is not what this list is for.
     */
    public static class Cors
    {

        private List<String> allowedOrigins = List.of();

        /** An immutable copy: exact origins, in the configured order. */
        public List<String> getAllowedOrigins()
        {
            return List.copyOf(allowedOrigins);
        }


        public void setAllowedOrigins(List<String> aAllowedOrigins)
        {
            allowedOrigins = List.copyOf(aAllowedOrigins);
        }
    }


    /** {@code editor.anonymous.*}. */
    public static class Anonymous
    {

        private boolean enabled;

        private @Nullable Duration refreshInterval;

        private int searchesPerMinute = 30;

        private int maxSearchResults = 50;

        public boolean isEnabled()
        {
            return enabled;
        }


        public void setEnabled(boolean aEnabled)
        {
            enabled = aEnabled;
        }


        /**
         * {@code editor.anonymous.refresh-interval}, DEPRECATED: the alias of
         * {@code editor.shared-store.refresh-interval} for one release (the packaged
         * {@code application.yaml} lets the new key default to this one). Null unless an
         * installation still sets it; the start-up log then names the new key.
         */
        public @Nullable Duration getRefreshInterval()
        {
            return refreshInterval;
        }


        public void setRefreshInterval(@Nullable Duration aRefreshInterval)
        {
            refreshInterval = aRefreshInterval;
        }


        /**
         * Anonymous searches per minute per client (security review L12); beyond that
         * {@code 429 RATE_LIMITED}. 0 disables the limit.
         */
        public int getSearchesPerMinute()
        {
            return searchesPerMinute;
        }


        public void setSearchesPerMinute(int aSearchesPerMinute)
        {
            searchesPerMinute = aSearchesPerMinute;
        }


        /** The {@code limit} an anonymous search is capped at (security review L12). */
        public int getMaxSearchResults()
        {
            return maxSearchResults;
        }


        public void setMaxSearchResults(int aMaxSearchResults)
        {
            maxSearchResults = aMaxSearchResults;
        }
    }


    /**
     * {@code editor.run.*} — the run workers (PLAN-rule-editor §5.8.5, review H5): every run is a
     * child JVM with a hard heap cap, killed at the wall-clock timeout; a bounded queue answers 503
     * beyond its limit; anonymous mode adds a per-IP rate limit.
     */
    public static class Run
    {

        private String maxHeap = "1g";

        private Duration timeout = Duration.ofSeconds(60);

        private int maxConcurrent = 2;

        private int maxQueued = 4;

        private Duration queueWait = Duration.ofSeconds(30);

        private int anonymousRunsPerMinute = 6;

        private @Nullable String classpath;

        private @Nullable String javaCommand;

        private int workerLogBytes = 16 * 1024;

        private int maxReportBytes = 32 * 1024 * 1024;

        private int anonymousMaxConcurrent = 1;

        private int anonymousMaxQueued = 2;

        private Duration anonymousTimeout = Duration.ofSeconds(20);

        private Duration anonymousExportTimeout = Duration.ofSeconds(60);

        public String getMaxHeap()
        {
            return maxHeap;
        }


        public void setMaxHeap(String aMaxHeap)
        {
            maxHeap = aMaxHeap;
        }


        public Duration getTimeout()
        {
            return timeout;
        }


        public void setTimeout(Duration aTimeout)
        {
            timeout = aTimeout;
        }


        public int getMaxConcurrent()
        {
            return maxConcurrent;
        }


        public void setMaxConcurrent(int aMaxConcurrent)
        {
            maxConcurrent = aMaxConcurrent;
        }


        public int getMaxQueued()
        {
            return maxQueued;
        }


        public void setMaxQueued(int aMaxQueued)
        {
            maxQueued = aMaxQueued;
        }


        public Duration getQueueWait()
        {
            return queueWait;
        }


        public void setQueueWait(Duration aQueueWait)
        {
            queueWait = aQueueWait;
        }


        public int getAnonymousRunsPerMinute()
        {
            return anonymousRunsPerMinute;
        }


        public void setAnonymousRunsPerMinute(int aAnonymousRunsPerMinute)
        {
            anonymousRunsPerMinute = aAnonymousRunsPerMinute;
        }


        /**
         * The worker's class path; blank derives it from this JVM ({@code bootstrap.dir}/lib/*
         * under the bootstrap launcher, else {@code java.class.path}).
         */
        public @Nullable String getClasspath()
        {
            return classpath;
        }


        public void setClasspath(@Nullable String aClasspath)
        {
            classpath = aClasspath;
        }


        /** The {@code java} to start; blank uses this JVM's own. */
        public @Nullable String getJavaCommand()
        {
            return javaCommand;
        }


        public void setJavaCommand(@Nullable String aJavaCommand)
        {
            javaCommand = aJavaCommand;
        }


        public int getWorkerLogBytes()
        {
            return workerLogBytes;
        }


        public void setWorkerLogBytes(int aWorkerLogBytes)
        {
            workerLogBytes = aWorkerLogBytes;
        }


        /**
         * The largest report a worker may answer (security review M5); a worker writing more is
         * killed and the run is {@code ABORTED TOO_LARGE}.
         */
        public int getMaxReportBytes()
        {
            return maxReportBytes;
        }


        public void setMaxReportBytes(int aMaxReportBytes)
        {
            maxReportBytes = aMaxReportBytes;
        }


        /**
         * Anonymous runs have a pool of their own (security review M4): this many workers, beside —
         * never taken from — {@code max-concurrent}.
         */
        public int getAnonymousMaxConcurrent()
        {
            return anonymousMaxConcurrent;
        }


        public void setAnonymousMaxConcurrent(int aAnonymousMaxConcurrent)
        {
            anonymousMaxConcurrent = aAnonymousMaxConcurrent;
        }


        /** Anonymous runs waiting for the anonymous pool; beyond that {@code 503 RUN_BUSY}. */
        public int getAnonymousMaxQueued()
        {
            return anonymousMaxQueued;
        }


        public void setAnonymousMaxQueued(int aAnonymousMaxQueued)
        {
            anonymousMaxQueued = aAnonymousMaxQueued;
        }


        /** The wall-clock timeout of an anonymous run (shorter than {@code timeout}). */
        public Duration getAnonymousTimeout()
        {
            return anonymousTimeout;
        }


        public void setAnonymousTimeout(Duration aAnonymousTimeout)
        {
            anonymousTimeout = aAnonymousTimeout;
        }


        /**
         * The wall-clock timeout of an anonymous package export's worker (owner 2026-12-04, Q43):
         * an export assembles whole families, a whole-corpus export measured 21–23 s, so it is not
         * bounded by the anonymous run timeout. Default 60 s, the signed-in run timeout's.
         */
        public Duration getAnonymousExportTimeout()
        {
            return anonymousExportTimeout;
        }


        public void setAnonymousExportTimeout(Duration aAnonymousExportTimeout)
        {
            anonymousExportTimeout = aAnonymousExportTimeout;
        }
    }


    /**
     * {@code editor.limits.*} — the size limits on analysed and run buffers (§5.8.5) and on request
     * bodies, the workspace lock wait, the login rate and the pre-login session lifetime (security
     * review M1, M2, L2, L9), and the caps on concurrent logged-in sessions
     * (PLAN-feature-rule-editor-session-limits SLM-C5: per mode server-wide, per user, the
     * read-only session lifetime and the idle time before an edit session may be evicted). Every
     * session setting is read at startup and refused when negative: the binding fails, and with it
     * the start.
     */
    public static class Limits
    {

        private int maxBufferBytes = 1024 * 1024;

        private int maxRequestBytes;

        private Duration workspaceLockWait = Duration.ofSeconds(30);

        private int loginsPerMinute = 10;

        private Duration preLoginSessionTimeout = Duration.ofMinutes(15);

        private int maxEditSessions;

        private int maxReadOnlySessions;

        private int maxSessionsPerUser;

        private Duration readOnlySessionTimeout = Duration.ZERO;

        private Duration evictIdleSession = Duration.ofMinutes(15);

        private static int cap(String aKey, int aValue)
        {
            if (aValue < 0)
            {
                throw new IllegalArgumentException(
                        "editor.limits." + aKey + " must be 0 (no limit) or more, not " + aValue);
            }
            return aValue;
        }


        private static Duration notNegative(String aKey, Duration aValue)
        {
            if (aValue.isNegative())
            {
                throw new IllegalArgumentException(
                        "editor.limits." + aKey + " must not be negative, not " + aValue);
            }
            return aValue;
        }


        public int getMaxBufferBytes()
        {
            return maxBufferBytes;
        }


        public void setMaxBufferBytes(int aMaxBufferBytes)
        {
            maxBufferBytes = aMaxBufferBytes;
        }


        /**
         * The configured request body limit; 0 (the default) derives it. Read through
         * {@link #effectiveMaxRequestBytes()}.
         */
        public void setMaxRequestBytes(int aMaxRequestBytes)
        {
            maxRequestBytes = aMaxRequestBytes;
        }


        /**
         * The request body limit in force (security review M2): the configured one, else four
         * buffers' worth — a run carries three buffers (rule, docs, scenario), JSON-escaped.
         */
        public long effectiveMaxRequestBytes()
        {
            return maxRequestBytes > 0 ? maxRequestBytes : 4L * maxBufferBytes;
        }


        /**
         * How long a request waits for its workspace's lock before it is refused with
         * {@code 503 WORKSPACE_BUSY} (security review M1): no request parks a thread for ever
         * behind another one of the same user.
         */
        public Duration getWorkspaceLockWait()
        {
            return workspaceLockWait;
        }


        public void setWorkspaceLockWait(Duration aWorkspaceLockWait)
        {
            workspaceLockWait = aWorkspaceLockWait;
        }


        /** Login attempts per minute per client (security review L9); 0 disables the limit. */
        public int getLoginsPerMinute()
        {
            return loginsPerMinute;
        }


        public void setLoginsPerMinute(int aLoginsPerMinute)
        {
            loginsPerMinute = aLoginsPerMinute;
        }


        /**
         * The lifetime of a session nobody has logged in to yet (the one {@code GET
         * /api/session/csrf} creates, security review L2); a login raises it to
         * {@code server.servlet.session.timeout}.
         */
        public Duration getPreLoginSessionTimeout()
        {
            return preLoginSessionTimeout;
        }


        public void setPreLoginSessionTimeout(Duration aPreLoginSessionTimeout)
        {
            preLoginSessionTimeout = aPreLoginSessionTimeout;
        }


        /**
         * {@code max-edit-sessions}: the most logged-in edit sessions the server holds at once; 0
         * (the default) = no limit. At the limit a new edit login evicts the least recently used
         * edit session idle for at least {@link #getEvictIdleSession()}, or is refused with
         * {@code 503 SESSIONS_FULL} when none is idle.
         */
        public int getMaxEditSessions()
        {
            return maxEditSessions;
        }


        public void setMaxEditSessions(int aMaxEditSessions)
        {
            maxEditSessions = cap("max-edit-sessions", aMaxEditSessions);
        }


        /**
         * {@code max-read-only-sessions}: the most logged-in read-only sessions the server holds at
         * once; 0 (the default) = no limit. At the limit a new read-only login is refused with
         * {@code 503 SESSIONS_FULL}.
         */
        public int getMaxReadOnlySessions()
        {
            return maxReadOnlySessions;
        }


        public void setMaxReadOnlySessions(int aMaxReadOnlySessions)
        {
            maxReadOnlySessions = cap("max-read-only-sessions", aMaxReadOnlySessions);
        }


        /**
         * {@code max-sessions-per-user}: the most logged-in sessions one user holds at once, both
         * modes together; 0 (the default) = no limit. At the limit the user's own least recently
         * used other session is evicted.
         */
        public int getMaxSessionsPerUser()
        {
            return maxSessionsPerUser;
        }


        public void setMaxSessionsPerUser(int aMaxSessionsPerUser)
        {
            maxSessionsPerUser = cap("max-sessions-per-user", aMaxSessionsPerUser);
        }


        /**
         * {@code read-only-session-timeout}: the idle lifetime of a read-only session; 0 (the
         * default) = {@code server.servlet.session.timeout}, the lifetime of an edit session. Read
         * through {@link #effectiveReadOnlySessionTimeout(Duration)}.
         */
        public Duration getReadOnlySessionTimeout()
        {
            return readOnlySessionTimeout;
        }


        public void setReadOnlySessionTimeout(Duration aReadOnlySessionTimeout)
        {
            readOnlySessionTimeout = notNegative("read-only-session-timeout",
                    aReadOnlySessionTimeout);
        }


        /**
         * The idle lifetime of a read-only session in force: the configured one, else (0) the
         * server's session timeout {@code aServerTimeout}, so an unconfigured read-only session
         * never outlives an edit session.
         */
        public Duration effectiveReadOnlySessionTimeout(Duration aServerTimeout)
        {
            return readOnlySessionTimeout.isZero() ? aServerTimeout : readOnlySessionTimeout;
        }


        /**
         * {@code evict-idle-session}: how long since an edit session's last request ended (the
         * container's last access time, which a request still running does not refresh) before a
         * new edit login at {@link #getMaxEditSessions()} may evict it (default 15 minutes): an
         * active author is never thrown out by another.
         */
        public Duration getEvictIdleSession()
        {
            return evictIdleSession;
        }


        public void setEvictIdleSession(Duration aEvictIdleSession)
        {
            evictIdleSession = notNegative("evict-idle-session", aEvictIdleSession);
        }
    }


    /**
     * {@code editor.shared-store.*} (PLAN-bugfix-rule-editor-no-storage-for-readonly 3.6): the bare
     * repository {@code <workspace-root>/.store.git} that holds every object fetched from the
     * forge, once, for all readers. Every duration is refused when negative: the binding fails, and
     * with it the start.
     */
    public static class SharedStoreSettings
    {

        private Duration maxAge = Duration.ofMinutes(1);

        private Duration minFetchInterval = Duration.ofSeconds(30);

        private Duration refreshInterval = Duration.ofMinutes(10);

        private Duration reprobeInterval = Duration.ofMinutes(5);

        private Duration probeGrace = Duration.ofMinutes(30);

        private Duration sourceIdle = Duration.ofHours(2);

        private int warnPacks = 200;

        private static Duration notNegative(String aKey, Duration aValue)
        {
            if (aValue.isNegative())
            {
                throw new IllegalArgumentException(
                        "editor.shared-store." + aKey + " must not be negative, not " + aValue);
            }
            return aValue;
        }


        /**
         * {@code max-age}: a login fetches from the forge when the store's last successful fetch is
         * older than this.
         */
        public Duration getMaxAge()
        {
            return maxAge;
        }


        public void setMaxAge(Duration aMaxAge)
        {
            maxAge = notNegative("max-age", aMaxAge);
        }


        /**
         * {@code min-fetch-interval}: a user's fetch within this time of the last successful one is
         * answered from the store as it is, so many users cannot multiply fetches.
         */
        public Duration getMinFetchInterval()
        {
            return minFetchInterval;
        }


        public void setMinFetchInterval(Duration aMinFetchInterval)
        {
            minFetchInterval = notNegative("min-fetch-interval", aMinFetchInterval);
        }


        /**
         * {@code refresh-interval}: how often the store is refreshed on a schedule — only while the
         * repository is served anonymously (a private repository is fetched by its users' own
         * tokens, never by the server).
         */
        public Duration getRefreshInterval()
        {
            return refreshInterval;
        }


        public void setRefreshInterval(Duration aRefreshInterval)
        {
            refreshInterval = notNegative("refresh-interval", aRefreshInterval);
        }


        /**
         * {@code reprobe-interval}: how long a session's read authorisation is believed before the
         * forge is asked again with the session's own token.
         */
        public Duration getReprobeInterval()
        {
            return reprobeInterval;
        }


        public void setReprobeInterval(Duration aReprobeInterval)
        {
            reprobeInterval = notNegative("reprobe-interval", aReprobeInterval);
        }


        /**
         * {@code probe-grace}: how long a session keeps reading what its last successful probe
         * covered while the forge cannot answer a probe.
         */
        public Duration getProbeGrace()
        {
            return probeGrace;
        }


        public void setProbeGrace(Duration aProbeGrace)
        {
            probeGrace = notNegative("probe-grace", aProbeGrace);
        }


        /**
         * {@code source-idle}: a commit's tree nobody read for this long is dropped from the memo
         * (a pointer and an id; the next read makes it again).
         */
        public Duration getSourceIdle()
        {
            return sourceIdle;
        }


        public void setSourceIdle(Duration aSourceIdle)
        {
            sourceIdle = notNegative("source-idle", aSourceIdle);
        }


        /**
         * {@code warn-packs}: the retention sweep warns when the store holds more pack files than
         * this (one arrives per non-empty fetch and none is ever removed); 0 disables the warning.
         */
        public int getWarnPacks()
        {
            return warnPacks;
        }


        public void setWarnPacks(int aWarnPacks)
        {
            if (aWarnPacks < 0)
            {
                throw new IllegalArgumentException(
                        "editor.shared-store.warn-packs must not be negative, not " + aWarnPacks);
            }
            warnPacks = aWarnPacks;
        }
    }


    /**
     * {@code editor.brand.*}: the look of the bundled SPA (PLAN-web-branding-and-theme §5.5). The
     * brand is a named folder — {@code brand.css} and an optional {@code brand.json} — looked up
     * under {@link #getDirectory() directory} first, then among the brands packaged with the SPA.
     * Read by {@link BrandResourceConfig}; inert in an API-only build.
     */
    public static class Brand
    {

        /**
         * The brand's name; {@code EDITOR_BRAND_NAME} ({@code EDITOR_BRAND} names this object,
         * selects nothing, and {@link BrandResourceConfig} refuses start-up on it).
         */
        private String name = "neutral";

        /**
         * Where extra brands live ({@code <directory>/<name>/brand.css}); blank = packaged only.
         */
        private @Nullable String directory;

        public String getName()
        {
            return name;
        }


        public void setName(String aName)
        {
            name = aName;
        }


        public @Nullable String getDirectory()
        {
            return directory;
        }


        public void setDirectory(@Nullable String aDirectory)
        {
            directory = aDirectory;
        }
    }


    /**
     * {@code editor.store.*} — the metadata store this instance seeds for itself (owner,
     * 2026-10-08): at start-up, in the background, when the store file is absent, refused for an
     * OLDER format, or was seeded by this instance from another source than the configured one.
     * Read by {@code StoreSeeding}; documented in {@code application.yaml}.
     */
    public static class Store
    {

        private final Seed seed = new Seed();

        public Seed getSeed()
        {
            return seed;
        }
    }


    /** {@code editor.store.seed.type}. */
    public enum SeedType
    {
        /** The Python engine's pickles of a cdisc-rules-engine tag on GitHub (no key needed). */
        GITHUB_PKL,
        /** The CDISC Library API (needs {@code api-key}). */
        API,
        /** Never seed: the store is mounted by hand. */
        NONE
    }


    /** {@code editor.store.seed.*}. */
    public static class Seed
    {

        /** The default {@code pkl-tag}: a tag of github.com/cdisc-org/cdisc-rules-engine. */
        public static final String DEFAULT_PKL_TAG = "v0.17.1";

        private SeedType type = SeedType.GITHUB_PKL;

        private String pklTag = DEFAULT_PKL_TAG;

        private @Nullable String apiKey;

        private @Nullable String codetablesDir;

        public SeedType getType()
        {
            return type;
        }


        public void setType(SeedType aType)
        {
            type = aType;
        }


        /**
         * The cdisc-rules-engine tag whose {@code resources/cache} pickles {@code GITHUB_PKL}
         * reads.
         */
        public String getPklTag()
        {
            return pklTag;
        }


        public void setPklTag(String aPklTag)
        {
            pklTag = aPklTag;
        }


        /**
         * The CDISC Library API key {@code API} seeds with. ⛔ A secret: never logged, never served
         * (not in {@code /api/info}, not in a reason or an error).
         */
        public @Nullable String getApiKey()
        {
            return apiKey;
        }


        public void setApiKey(@Nullable String aApiKey)
        {
            apiKey = aApiKey;
        }


        /**
         * The folder of the user's CDISC codetable mapping files a seed reads into the store's
         * codetables part (PLAN-corej-engine-sdtm-increment-gaps G-350); blank = none, and the
         * seeded store then holds no codetables (an editor seed always refreshes). The folder is
         * part of the seed's source: naming another one (or none) re-seeds at the next start.
         */
        public @Nullable String getCodetablesDir()
        {
            return codetablesDir;
        }


        public void setCodetablesDir(@Nullable String aCodetablesDir)
        {
            codetablesDir = aCodetablesDir;
        }


        /** Never the key: only whether one is set. */
        @Override
        public String toString()
        {
            return "Seed[type=" + type + ", pklTag=" + pklTag + ", apiKey="
                    + (apiKey == null || apiKey.isBlank() ? "<unset>" : "<set>")
                    + ", codetablesDir=" + codetablesDir + "]";
        }
    }
}
