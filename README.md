# cumba-oss-corej-rule-editor-rest

The REST half of the coreJ **rule editor** — a rule review and test tool for a coreJ rule corpus
kept in git (the public one is [cumba-oss-corej-rules](https://github.com/cumba-oss/cumba-oss-corej-rules)).
The SPA is [cumba-oss-corej-rule-editor-web](https://github.com/cumba-oss/cumba-oss-corej-rule-editor-web);
the engine behind it is [cumba-oss-corej](https://github.com/cumba-oss/cumba-oss-corej).
Part of the [cumba-oss](https://github.com/cumba-oss) set, licensed under the AGPL-3.0 (`LICENSE`).
An instance runs against **whatever repository it is configured for**, on Gitea or GitHub.

⛔ **Nothing here is published to Maven Central** — this is an application, delivered as the
runnable bundle attached to the forge release (excluded via `excludeArtifacts` in the pom's
`deploy-central` profile).

**What it does:** login against the forge, one shared object store for every reader and one git
workspace per author (made by the author's first write), branches / tags / files /
commit / push under the server-side rules, the Explorer tree and the search (free text + the
semantic filters); and, through the engine's authoring API (`cumba-oss-corej-authoring`,
`cumba-oss-corej-ruletest`, `PLAN-rule-authoring-api`), the analysis of a rule buffer with its
diagnostics, derived fields and scope universe, the completion and tooltip catalogues, the
scenario list, related rules, the scenario grid over the engine's text-faithful `.cdt` document,
and the run of one rule buffer against one scenario buffer in a child JVM worker — the corpus
gate's own code, so the editor's verdict **is** the gate's. Packaged as the `cumba-oss-bootstrap`
distribution bundle with the opt-in bundled SPA, the CORS allow-list, the docker files and the CI
workflow with its smoke test.

## What it is bound to

One instance serves **one git repository** (`editor.repository.url`) on **one forge**
(`editor.forge.type` = `gitea` | `github`, `editor.forge.api-url`). There is no user management:
at login the user supplies a login name and a personal access token for that forge; the token is
probed (`GET /user`, `GET /repos/{owner}/{repo}`, and the git `receive-pack` advertisement) and
decides the mode:

| probe result | mode |
|---|---|
| cannot read the repository (Gitea answers **404**, never 401) | login refused (`401 FORGE_REFUSED`) |
| can read, cannot push — by role **or by token** | `READ_ONLY`: open, edit buffers, run them, switch to any branch **or tag** to review it (the session's view moves, nothing on disk); save / commit / push / delete branch answer `403 READ_ONLY` |
| can read, role may push **and** the token passes the receive-pack probe | `EDIT` |

The login is also authorised at git level: the forge's upload-pack advertisement must accept the
user's own token (`401 FORGE_REFUSED` otherwise), and every session is probed again whenever the
store holds content newer than its last successful probe covers, and after
`editor.shared-store.reprobe-interval` (5 min). Only a definitive 401 / 403 / 404 ends a session; a
forge that cannot answer keeps it on what its last probe covered for `probe-grace` (30 min), then
`502 FORGE_UNAVAILABLE` until it answers.

### Storage: one shared store, a workspace per author

- **The shared store** `<editor.workspace-root>/.store.git` is ONE bare repository holding every
  branch and tag of the bound repository, fetched with the requesting session's own token (none for
  a public repository; no token is ever stored). **A user without write access costs the server no
  storage of their own**: a read-only session — and an editor until their first write — reads the
  tree of the branch or tag it looks at straight out of the store. A login creates nothing on disk.
- **An author's workspace** `<editor.workspace-root>/<forge user id>/` appears with the author's
  **first write** (save, commit, create branch …), on the branch in view. It holds the repository's
  files once plus the author's own commits and borrows the whole history from the store
  (`objects/info/alternates`, a relative path). It is kept across sessions (the next session
  resumes the branch).
- ⛔ **`.store.git` is not a cache.** It is append-only on purpose — workspaces borrow its objects.
  **Never delete it while any workspace directory exists, and never run `git gc` / `repack` on
  it**: either corrupts every workspace. The service never collects it (`fetch.autogc`, `gc.auto`
  and `gc.autopacklimit` are off in it); it keeps everything ever fetched, one pack per fetch that
  brought something, and the retention sweep logs its size and warns above
  `editor.shared-store.warn-packs` (200).
- **The cap** — `editor.workspace.max-count` (default **50**; `max-bytes`, default off), **read at
  startup: restart the service to change it**. At the cap an author's first save evicts the least
  recently used workspace that holds no unsaved work, was idle for `editor.workspace.evict-idle`
  (1 h) and whose user is not logged in; with none evictable the save is refused before anything is
  written (`503 WORKSPACE_CAPACITY`) and the edits stay in the author's browser tab.
- **Two retentions**, both read at startup and measured from the last use; a workspace whose user
  is logged in is never deleted:
  - `editor.workspace.retention-clean` (default **1 day**): a workspace with nothing uncommitted
    and nothing unpushed is deleted — it is a copy of what the forge has and comes back with the
    next save;
  - `editor.workspace.retention-with-work` (default **7 days**): **A workspace with unsaved
    (uncommitted or unpushed) work is deleted after 7 days without use; that work is lost. Push
    your work to keep it.** There is no backup and no restore.

  `0` disables that retention; a negative value is refused at startup.
  `editor.workspace.retention-days` is the deprecated name of `retention-clean` (in days), honoured
  for one more release with a warning in the log. An installation that still sets
  **`retention-days: 0`** — which meant "never delete" — keeps that meaning for unsaved work too:
  `retention-with-work` is off there until it is set itself (the start-up log says so).
  `GET /api/info` → `workspaceRetention` names both times in words; the SPA states the one for
  unsaved work under its push actions.
- **A removed workspace leaves a notice.** Eviction and retention write
  `<editor.workspace-root>/.evicted/<forge user id>` before they delete: the user's next login
  continues on the branch the workspace was on and is told when and why it went, and which unsaved
  work was lost (`GET /api/session` → `notice`; an author's session only — a read-only session owns
  no workspace). Until the notice is dismissed (`POST /api/session/notice/dismiss`) or the author
  writes again, a save, commit, discard, push or update stamped for another branch is
  `409 WORKSPACE_EVICTED` — never a silent write elsewhere — as long as the forge still has the
  branch to continue on. Creating a new branch is never refused: it is the author's explicit
  choice of where to write, and it makes the workspace again.
- **Upgrading from a version that cloned per login:** once, right after the first fetch of the
  shared store (for a private repository: the first login after the upgrade), every old workspace
  that is clean and holds only commits that were on the forge is deleted — the read-only users'
  clones in full — and the log names the workspaces kept because they hold work (they then fall
  under `retention-with-work`). **The kept workspaces are marked as used at that moment, and the
  retention sweep deletes nothing before this clean-up ran**: the seven days of a workspace with
  work count from the upgrade, never from a last use before it. With anonymous mode on, the store
  is fetched at start-up and the clean-up runs then. The marker
  `<editor.workspace-root>/.p30-migrated` records that it ran.
- **What is no workspace is left alone.** A numbered directory under the root without a repository
  in it counts for no cap and is never swept, evicted or migrated (the user's first save replaces
  it); a workspace that cannot be opened is kept, logged, and never stops a sweep, an eviction or
  the clean-up.

**Anonymous read** (`editor.anonymous.enabled`, default off) is an opt-in for a **public**
repository only: the default branch's tree in the shared store is served read-only to requests
without a session, from a commit snapshot; the store is then refreshed on a schedule
(`editor.shared-store.refresh-interval`, default 10 min). Every refresh first probes anonymous
visibility (`GET <clone-url>/info/refs?service=git-upload-pack` without credentials — a probe
reads the ref advertisement, it is never a fetch) and acts on its three answers:

| probe answer | HTTP | what the mode does |
|---|---|---|
| **public** | 200 | fetches without credentials and moves the snapshot to the default branch's head; a mode that was off is on again |
| **not public** | 401, 403, 404, any 3xx (redirects are never followed: a repository that moved or was renamed no longer lives at the configured URL) | switches off at once and drops the snapshot (logged once); reads without a session answer `401 ANONYMOUS_READ_OFF` |
| **no answer** | 429, 5xx, any other status, a timeout, an unreachable forge | changes nothing and fetches nothing: the mode keeps serving its snapshot, and every such refresh logs a warning with how long the probe has gone unanswered |

The scheduled refresh keeps probing while the configuration says on, so a repository that turned
private is **served again by itself once it is public again**; while it is not public it is only
probed, never fetched on a schedule (only its users' own tokens fetch it). Authenticated reading
continues whatever the mode does. `GET /api/info` answers `anonymousRead` (served right now).

## Server-side rules (PLAN-rule-editor §5.8) — each has a test

- **Authorization** — mode comes from the session's probe; the workspace comes only from the
  principal, never from a parameter. Read-only ⇒ `403 READ_ONLY` on every mutating endpoint.
- **Path containment** — file paths are repository-relative and on the allow-list
  `rules-src/checks/**`, `rules-src/docs/**`,
  `src/test/resources/net/cumba/corej/core/ruletestsuites/**` (sidecars included). Absolute
  paths, `..`, any `.git` segment and any hidden segment answer `400 BAD_PATH`; the resolved path
  must stay inside the clone with symlinks not followed, and no symlink is ever read or listed.
  One file outside those trees is **tracked** without being on the allow-list:
  `rules-src/package-standards.json` (PLAN-feature-rule-editor-packaging PK-C4). It is written
  only by `PUT /api/packages/standards`, as a structured edit — never as free text: `GET` / `PUT
  /api/files/content` and `GET /api/files` keep answering `400 BAD_PATH` for it — and status,
  commit and discard include it like any saved rule (an exact path, never `rules-src/**`).
- **No hooks, no symlinks in clones** — every clone has `core.symlinks=false` and
  `core.hooksPath` pointing at the empty, server-owned `editor.workspace.hooks-dir` (default
  `<workspace-root>/.hooks-disabled/`; the container image's is root-owned and read-only). ⚠ That
  setting is the control: commits also pass `--no-verify`, which skips only `pre-commit` /
  `commit-msg` — JGit still runs `post-commit` from the hooks directory (the test plants it).
- **The default branch is read-only** — file writes, commits, pushes and updates on it answer
  `409 DEFAULT_BRANCH` (compared case-insensitively); changes reach it through a pull request.
  ⚠ The editor's check is a convenience, frozen at clone: the **forge's branch protection** on
  the default branch is the real barrier — keep it on.
- **Branch names are ref names** — every name a request carries (create, switch, delete,
  update) is checked as a valid ref name not starting with `-` before JGit sees it
  (`400 BAD_REQUEST`).
- **Clean tree for branch switch and update-from-\*** — `409 DIRTY_TREE` names the files.
- **Discard is commit's inverse** — `POST /api/discard` acts on exactly the set a commit would
  stage (the uncommitted changes under the allow-list): a path HEAD holds is restored from HEAD
  (index and working tree), a path HEAD lacks is unstaged and deleted, and the directories it
  alone filled are removed up to the allow-list root. HEAD, other branches, the push ledger,
  changes outside the allow-list (never produced through the API — they keep the tree dirty, as
  they keep a commit from cleaning it) and git-ignored files are never touched. The request names
  the files the user confirmed; they must equal the current set, else `409 STALE` with the
  current `paths` and nothing is discarded. The file system is acted on only for paths `git status`
  reported, never for a client-supplied path, and every one passes the containment check (no
  symlink element) before the first change — one refused path leaves the tree as it was.
- **Optimistic concurrency** — every mutating request carries the client's `branch` and `head`
  (and `blob` for a file write); a mismatch is `409 STALE` with the current `branch` / `head`,
  and the UI reloads. Every access to a workspace runs under its lock, reads included — waited
  for at most `editor.limits.workspace-lock-wait`, then `503 WORKSPACE_BUSY` (a workspace that was
  removed meanwhile is looked up once more; removed again, `500 WORKSPACE_RETIRED`); even the commit
  identity and the last-use marker a request records are written under it (a push saves the same
  `.git/config`). Nothing slow holds
  it: a run exports under it and runs outside it, the search index is prepared under it and built
  outside it, from the HEAD snapshot plus the changed files read under the lock.
- **Packages are the corpus build's** (PLAN-feature-rule-editor-packaging) — a package is not a
  folder but a `(family, standard, version)` triple the rules' `Standards` name; the listing, the
  assembly, the manifest and the validation are the authoring API's `PackageAssembler` /
  `PackageExporter` / `PackageManifestBuilder`, the code the corpus generator itself runs, so the
  editor's export and the corpus gate cannot disagree. A new family is not created here (a
  corpus change by hand: the family rosters). The export runs as a job of the run pool in a
  child worker (the engine load compiles user expressions): its input — the view's rules,
  `package-standards.json`, `rules-src/LICENSE` and the rule-id-map registers — is exported under
  the workspace lock, the worker runs without it, and its zip is a scratch file under
  `<workspace-root>/.runs/`, streamed back and deleted.
- **Push is never forced** — `409 NON_FAST_FORWARD` offers *update from remote branch*.
- **A conflicting merge is aborted** by resetting to the pre-merge HEAD, `409 MERGE_CONFLICT`
  naming the paths.
- **Push status: "pushed" means "was on the forge"** — while a branch's remote-tracking ref
  exists, the branch is *unpushed* when it is ahead of it. Without one (never pushed, or deleted on
  the forge and pruned) it is pushed when HEAD is the SHA this server last pushed (kept in
  `.git/config`, never in the tree), or every commit it has beyond the remote-tracking refs is in
  the shared store's own object database (which holds only what was fetched from the forge), or its
  net change is contained in the remote default branch (squash-merged). So a branch that was only
  reviewed, or squash-merged, and deleted on the forge stops counting as unpushed after a fetch
  with prune — *delete branch* removes it and it no longer keeps its workspace on disk — while a
  commit made here is never taken for one that was on the forge.
- **A workspace fetches through the store** — *Fetch*, create-branch and update-from-* refresh the
  shared store on the session's own token and set the workspace's remote-tracking refs from what
  the session may read; `origin` is the forge for pushes only. After a push the store is fetched at
  once, so reviewers see the pushed commits.
- **Tags are reviewable, never writable** — a switch to a tag (`kind: TAG`) moves the session's
  view to the commit the tag peels to; every write is then `409 TAG_VIEW`.
- **Transports time out** — every fetch, push and ls-remote has
  `editor.workspace.git-timeout` (60 s).
- **Retention and eviction delete under the lock** — the check and the deletion happen in one hold
  of the workspace's lock; a workspace whose lock a request holds is kept.
- **Request limits** — a request body above `editor.limits.max-request-bytes` (default four
  buffers) answers `413 TOO_LARGE` before anyone reads it; logins are limited to
  `editor.limits.logins-per-minute` per client (`429 RATE_LIMITED`); anonymous searches to
  `editor.anonymous.searches-per-minute` with at most `max-search-results` hits. A *client* is the
  TCP peer, or — behind one of `editor.trusted-proxies` — the right-most untrusted
  `X-Forwarded-For` hop; IPv6 counts by its `/64`. Trust only the proxies' own addresses: a
  client inside a trusted block cannot be told from a proxy. The same list gates the forwarded scheme, host and port
  (§"Session and CSRF"); `X-Forwarded-For` and the remote address are never rewritten by it.
- **No server path in an answer** — an I/O failure answers a generic text, a 5xx message has the
  workspace root replaced by `<workspaces>`, the store's reason names its file only.

## Session and CSRF

Session cookie `HttpOnly; Secure; SameSite=Lax`, never persisted, 8 h timeout (a session nobody
has logged in to: `editor.limits.pre-login-session-timeout`, 15 min); the token lives only in the
server-side session and is handed to JGit in memory. CSRF is on for every mutating request, **the
login included**: `GET /api/session/csrf` → send the token as `X-CSRF-TOKEN`. The login rotates
both the session id and the CSRF token: re-fetch it after login and after logout. Unauthenticated
API calls answer `401` as a problem, never a redirect — the read endpoints, the buffer-in POSTs
included, are decided by the security chain before a body is read.

**Session limits** (`editor.limits.*`, read at startup; environment `EDITOR_LIMITS_…`, e.g.
`EDITOR_LIMITS_MAX_EDIT_SESSIONS`). Only logged-in sessions count — pre-login sessions and
anonymous reads never do:

| setting | default | effect |
|---|---|---|
| `max-edit-sessions` | `0` (no limit) | an edit login at the cap ends the least recently used edit session idle for at least `evict-idle-session`; when none is idle it answers `503 SESSIONS_FULL` (an active author is never thrown out) |
| `max-read-only-sessions` | `0` (no limit) | a read-only login at the cap answers `503 SESSIONS_FULL` |
| `max-sessions-per-user` | `0` (no limit) | both modes together; a user at the cap loses their own least recently used other session (`503 SESSIONS_FULL` only while every other one is itself still logging in) |
| `read-only-session-timeout` | `0` = `server.servlet.session.timeout` | the idle lifetime of a read-only session, so abandoned ones free their slot sooner |
| `evict-idle-session` | `PT15M` | how long since an edit session's last request ended (the container's last access) before an edit login at the cap may end it |

A negative value refuses the start. Whenever `max-edit-sessions` is set, set
`max-sessions-per-user` too: without it one author's tabs can fill the edit cap, and each further
login of theirs ends another author's idle session. `503 SESSIONS_FULL` carries `mode` (`EDIT` / `READ_ONLY`)
and `limit` (the per-user refusal also `scope: USER`), and no `Retry-After` (a slot frees at an unknown time). An ended session's next
request that needs a session answers `401 SESSION_EVICTED` once (`mode`, `reason`: `USER_LIMIT`
or `EDIT_LIMIT`) — also when that request is a mutating one whose CSRF token died with the
session — then `401 UNAUTHENTICATED`; `GET /api/session/csrf`, the login, `GET /api/info`
and anonymous GETs never see it, so a stale cookie never blocks the re-login. The SPA treats it
like an expired session: its buffers are kept and it asks for the token again. ⚠ Ending an
author's last session makes them *away*, so their workspace becomes eligible for eviction and
retention (§"Storage") exactly as after a timeout — never sooner than those rules allow (eviction
still takes only a workspace holding no unsaved work; retention keeps its own clocks).

⚠ **HTTPS.** The forge token lives in the session, so the cookie stays `Secure`: serve the editor
through a TLS-terminating proxy (which also sets HSTS). Plain HTTP to anything but `localhost` is
**not supported** — Chrome and Firefox send a `Secure` cookie to `http://localhost`, so a local
developer run works as it is. Trial opt-out ONLY, for a throw-away instance:
`--server.servlet.session.cookie.secure=false` (compose: `COOKIE_SECURE=false`).

⚠ **Behind a TLS-terminating proxy** the browser's `Origin` is `https://host`, while the proxy
talks plain HTTP to the service. The CORS check compares the two, so the service must learn the
outer scheme, host and port: it reads `X-Forwarded-Proto`, `X-Forwarded-Host` and
`X-Forwarded-Port` — and only from a TCP peer listed in `editor.trusted-proxies`
(`TrustedForwardedHeadersFilter`; `Forwarded`, `X-Forwarded-Prefix` and `X-Forwarded-Ssl` are
never read, and `server.forward-headers-strategy` is pinned to `none`). Without that, every
request carrying an `Origin` — the login, every save — answers **403 `Invalid CORS request`**,
while GETs without one (health checks, curl) stay green.
- **Two apps** (shape 2 below): the service's peer is the SPA's nginx, which forwards the outer
  proxy's `X-Forwarded-Proto` / `-Host` / `-Port` (`docker/nginx.conf` in the web repo); list
  nginx in `editor.trusted-proxies` (compose does: its network's subnet).
- **Bundled** (shape 1): the TLS proxy is the peer — list **that proxy** in
  `editor.trusted-proxies`, or the login stays refused.
- **What the outer proxy must do**, because whatever it passes on is believed: **overwrite**
  `X-Forwarded-Proto`, keep `Host` (or set `X-Forwarded-Host`), and **drop** a client's
  `X-Forwarded-Host` / `X-Forwarded-Port`. Caddy's `reverse_proxy` and an nginx with
  `proxy_set_header X-Forwarded-Proto $scheme; proxy_set_header Host $http_host;` do the first
  two (`$http_host`, not `$host`, which drops a non-default port). Caddy passes a client's
  `X-Forwarded-Port` through: add `header_up -X-Forwarded-Port` to its `reverse_proxy`.
  A set `X-Forwarded-Host` must carry a non-default port (`host:8443`): once it is present the
  port is no longer taken from `Host`, so a proxy on :8443 sending `X-Forwarded-Host $host`
  gets **403 `Invalid CORS request`**.
  Listing the outer proxy in `editor.trusted-proxies` as well matters only for the
  `X-Forwarded-For` hop walk of the per-client limits.

## The API

Errors are RFC 9457 problems (`application/problem+json`) with a stable `code` property; extra
properties as noted. The full contract is the committed [`openapi.snapshot.json`](openapi.snapshot.json)
(served live at `/v3/api-docs`, Swagger UI at `/swagger-ui.html`); `OpenApiSnapshotTest` reds when
the served document drifts from the file — regenerate with
`mvn -Dopenapi.snapshot.write=true test -Dtest=OpenApiSnapshotTest` and commit it with the change.

| method, path | request | response | errors |
|---|---|---|---|
| `GET /api/info` | — | `{service, version, commit, repository{url, owner, name, forge}, anonymousRead}` | — |
| `GET /api/session/csrf` | — | `{headerName, parameterName, token}` | 500 `CSRF_INACTIVE` (a misconfigured server) |
| `POST /api/session/login` | `{login, token}` | `SessionInfo {id, login, name, email, mode, defaultBranch}` | 400 `BAD_REQUEST`, 401 `FORGE_REFUSED`, 403 `CSRF`, 502 `FORGE_UNAVAILABLE`, 503 `SESSIONS_FULL{mode, limit}` (the session limits, §"Session and CSRF") |
| `GET /api/session` | — | `SessionInfo` (+ `notice` while a removed workspace's notice stands) | 401 `UNAUTHENTICATED` |
| `POST /api/session/logout` | — | 204 | — |
| `POST /api/session/notice/dismiss` | — (drops a removed workspace's notice and with it the `409 WORKSPACE_EVICTED` refusal) | 204 | 401 `UNAUTHENTICATED` |
| `GET /api/status` | — | `{branch, head, defaultBranch, readOnly, uncommitted[{path, kind}], ignored[…], unpushed{unpushed, hasTrackingRef, aheadCount, behindCount, commits[{sha, message, author}]}, refKind: BRANCH\|TAG, workspace, anonymous}` — without a workspace of its own (`workspace: false`) nothing is uncommitted or unpushed; `anonymous` is false for every session | 401 |
| `GET /api/status` (no session, anonymous read on) | — | the snapshot's view: `branch` = `defaultBranch` = the default branch, `head` = the snapshot commit, `readOnly: true`, `uncommitted` / `ignored` empty, `unpushed` nothing ahead, `refKind: BRANCH`, `workspace: false`, `anonymous: true` — ⚠ also the answer to a request whose session **expired** (its cookie no longer authenticates): a client holding a session reads `anonymous: true` as the session lost | 401 `ANONYMOUS_READ_OFF` (configured, serving nothing right now), 401 `UNAUTHENTICATED` (not configured) |
| `GET /api/branches?fetch=` | `fetch=true` refreshes the shared store (and an author's tracking refs from it) first | `{current, defaultBranch, head, branches[{name, kind: LOCAL\|REMOTE, head, current, isDefault, unpushed?}], tags[{name, head, current}]}` | 401, 502 |
| `POST /api/branches` | `{name, branch, head}` — from the remote default branch, checked out | `Branches` | 400, 403 `READ_ONLY`, 409 `STALE` / `DIRTY_TREE` / `BRANCH_EXISTS` / `DEFAULT_BRANCH` |
| `POST /api/branches/switch` | `{name, kind?: BRANCH\|TAG, branch, head}` — a local or a remote branch, or a tag for review (writes then `409 TAG_VIEW`) | `Branches` | 404, 409 `STALE` / `DIRTY_TREE` |
| `POST /api/branches/delete` | `{name}` — a local branch of the author's workspace holding nothing unpushed | `Branches` | 403 `READ_ONLY`, 404 (also without a workspace), 409 `UNPUSHED` / `CURRENT_BRANCH` |
| `POST /api/branches/update-from-default` | `{branch, head}` | `{merge{ref, status: ALREADY_UP_TO_DATE\|FAST_FORWARD\|MERGED, head}, branch, head}` | 403, 409 `STALE` / `DIRTY_TREE` / `DEFAULT_BRANCH` / `MERGE_CONFLICT{ref, paths, head}` |
| `POST /api/branches/update-from-remote` | `{branch, head}` — `origin/<current>` | as above | as above, 404 when the remote branch is gone |
| `POST /api/commit` | `{message, branch, head}` — stages every saved change under the allow-list | `{commit{sha, message, author}, branch, head}` | 400, 403, 409 `STALE` / `DEFAULT_BRANCH` / `NOTHING_TO_COMMIT` |
| `POST /api/discard` | `{paths, branch, head}` — `paths` = the confirmed `status.uncommitted` paths | `{discarded[{path, kind}], branch, head}` | 400 (no `paths`), 400 `BAD_PATH` (a planted symlink), 403 `READ_ONLY`, 409 `STALE{branch, head[, paths]}` |
| `POST /api/push` | `{branch, head}` | `{push{branch, head, status: OK\|UP_TO_DATE, created}, pullRequestUrl}` | 403, 409 `STALE` / `DEFAULT_BRANCH` / `NON_FAST_FORWARD`, 502 |
| `GET /api/files?path=` | a directory on the allow-list | `{path, entries[{name, directory, size}], branch, head}` | 400 `BAD_PATH{path}`, 401 |
| `GET /api/files/content?path=` | a file on the allow-list | `{path, content, blob, branch, head}` | 400, 401, 404 |
| `PUT /api/files/content` | `{path, content, branch, head, blob}` — `blob` null when creating | `{path, blob, branch, head}` | 400, 403 `READ_ONLY`, 409 `STALE{branch, head}` / `DEFAULT_BRANCH` |
| `GET /api/templates/rule?id=&openIds=&standard=&version=` | a typed rule id; `openIds` = the ids of the client's unsaved rule tabs; `standard` + `version` (together, optional; letters and digits, `.` or `-` between them) — *new rule in this package*: the template's first `Standards` entry names that package (`Name` + `Version`; a TIG leg package `TIG-<LEG>` as `Name: "TIG"` with the leg in `Substandard`) | `{family, checkPath, checkText, docsPath, docsText, scenarioDir, warnings[]}` — the general template (only the id and the organisation filled; both files open with the licence header made from the view's own `rules-src/LICENSE`), its paths, and the id check's warnings, never a refusal: a view whose `rules-src/LICENSE` is missing or names no licence (the files then carry no header), a letter code the family does not use, an id that differs from one of the family's checks only by dashes, an id named in `registers/`, `documentation/` or `src/test/java/` (a CDISC id named bare — `CG0570`, `AD0039-A`, `SEND-0001` — included; the index is built once per content of those trees) | 400 `BAD_REQUEST` (the family's grammar refuses the id; a `standard` without a `version` or the reverse, or either malformed), 401, 403 `READ_ONLY`, 409 `TAG_VIEW`, 409 `RULE_EXISTS` (the view has the id's check, docs or scenarios, or the client holds it open) |
| `POST /api/templates/strip` | `{text}` | `{text, removed}` — the text without the fields it still leaves empty (keys and list items without a value, and what they leave empty) and how many were removed; a text that is no YAML mapping comes back unchanged with 0 | 400 `BAD_REQUEST` (no `text`), 401, 403 `CSRF` |
| `GET /api/explorer` | — | `{branch, head, anonymous, families[{name, rules[{id, path, docsPath?, marker: CLEAN\|MODIFIED\|NEW}]}]}` | 401 |
| `GET /api/search?q=&limit=` + `variable=`, `scope=`, `function=`, `status=`, `standard=`, `version=`, `noScenarios=` | words ANDed, quotes make a phrase; the semantic filters are ANDed with the text: *mentions variable* (`AETERM` also finds a `--TERM` rule whose scope reaches AE, through its domains or — via the store — its class; case-insensitive), *scoped to* a domain or class (explicit scope only, never `ALL`), *uses function*, status, standard + version, *has no scenarios* | `{branch, head, query, hits[{id, family, path, docsPath?, description, snippets[{file: check\|docs, line, text}]}], total, truncated}` | 401 |
| `POST /api/analyse` | `{path, content, docs?}` — the check buffer; the docs buffer when the client holds one, else the branch's sidecar | `{branch, head, analysis{coreId, loaded, parked, diagnostics[{code, severity, message, path?, range?{startLine, startColumn, endLine, endColumn} (1-based, inclusive), document: CHECK\|DOCS}], derived?{sensitivity, sensitivityConfidence, sensitivityRationale, outputVariables{effective, authored, excluded, derived}, authorities?, evaluationDomain?, wildcardNames}, scope{products, missingProducts, datasets[{product, name, datasetClass?, dataStructure?, inScope, mismatch?}], variables[{name, label?, type?, core?, role?, codelists, datasets, products, classLevel, concrete}]}, referencedVariables[{name, where, quoted}], bindings, storeAvailable}}` | 400 `BAD_PATH`, 401, 413 `TOO_LARGE` |
| `GET /api/engine/functions` | — | `{functions[{name, kind, signature, parameters[{name, type, required, collector, description?}], returnType?, summary?, sections}]}` — the registry joined with the branch's `rule-guide/reference/functions.md` | 401 |
| `GET /api/engine/cdt-directives` | — | `{directives[{name, syntax?, summary?, sections}]}` — the engine's scenario directives (`#!RuleTest`, then `RuleTestCdt.DIRECTIVES`) joined with the branch's `rule-guide/reference/scenario-directives.md`; without the page the names come back alone | 401 |
| `GET /api/engine/schema` | — | the branch's `rule-check.schema.json` (`documentation/` or `schema/`) | 401, 404 `NO_SCHEMA` |
| `GET /api/engine/ct?codelist=&term=` | a C-code or submission value; `term` narrows to one term | `{query, hits[{ctPackage, conceptId, submissionValue, name, preferredTerm, definition, extensible, termCount, terms[{conceptId, submissionValue, preferredTerm, definition}]}]}` — newest package first, empty without a store | — |
| `GET /api/scenarios?rule=` | a rule id | `{branch, head, rule, family, suite{directory, scenarios[{name, path, coreId?, expect?, domain?, expectViolationCount?, expectViolationAtCount, datasets, sidecars, parseError?, size}], otherFiles}}` | 400, 401 |
| `GET /api/related?rule=` | a rule id | `{branch, head, rule, related[{coreId, relation, via, family, path, exists}]}` — shared authority references across families; the equivalence / relation classes and minted parentage where the branch carries the registers (§5.5) | 400, 401 |
| `POST /api/cdt/parse` | `{content}` | `{datasets[{name, label?, attrs, fence, columns[{name, type, label?, length?, format?, codelist?, attrs}], rows[][]}], directives[{line, name, text}], error?}` — cells in the parser's field encoding: an unquoted missing sentinel (`.`, `._`, `.A`…`.Z`) bare, a literal that looks like one backslash-escaped, text otherwise | 401, 413 |
| `POST /api/cdt/splice` | `{content, dataset, index?}` — one block rewritten by the grid, addressed by its position in `parse`'s `datasets` (else the first block of `dataset.name`) | `{content}` — only that block's `col` lines and rows change (comments between its rows are dropped) | 400 `CDT_UNREPRESENTABLE` (the engine's message), 400 `CDT_HEADER_READ_ONLY` (`dataset`'s label / attrs / fence differ from the block's — the dataset line and fence are read-only), 401, 413 |
| `POST /api/cdt/expectations` | `{content, lines, expect?}` — the confirmed `#expectViolation*` lines (required; `[]` clears them) and, for a run's proposal, its `expect` (`violation` \| `noViolation`) | `{content}` — the old lines replaced at the canonical position; with `expect`, the `#test` line's `expect=` set to it (and `#expect-execution-error` / `#expect-abort`, which only another verdict admits, dropped) | 400, 401, 413 |
| `POST /api/run` | `{path, content, docs?, scenarioPath, scenarioContent}` — the rule buffer and the scenario buffer (saved or not) | `{branch, head, path, scenarioPath, report{outcome: PASS\|FAIL\|ABORTED, code, detail, scopeGate, evaluation?, skip?, verdict?, locations?, results[], findings[{ruleId, dataset?, row, usubjid?, seq?, keys, values, level?, unit, groupKey, namedColumns, message?}] (maps in the engine's order; `dataset` is the primary dataset the rule ran on, `#test domain=`, as the v2 report names it), reportJson? (the v2 report document), expectations?{count, ats, lines, expect, testLine}, ruleDiagnostics, durationMs, worker: child\|inline}}` — `path` / `scenarioPath` name what ran, so *take actual as expected* binds to the run's scenario; `expectations` proposes `expect=violation` with the lines when the rule fired, `expect=noViolation` with none when nothing fired on a scenario that expected a violation, and `testLine` is the rewritten `#test` line; codes beyond the engine's: `RULE_ERRORS`, `PARKED`, `PARSE`, `TIMEOUT`, `WORKER_FAILED`, `TOO_LARGE` (the report exceeded `editor.run.max-report-bytes`), `INTERRUPTED` (the run was interrupted, e.g. server shutdown), `REPORTED_ABSENT` (a `#reported-absent` name the rule's package does not report) | 400 `BAD_PATH`, 401, 409 `RUN_IN_PROGRESS` (one run at a time per user / anonymous client), 413 `TOO_LARGE`, 429 `RATE_LIMITED` (anonymous), 503 `RUN_BUSY`, 503 `WORKSPACE_BUSY` |
| `GET /api/packages` | — | `{branch, head, families[], packages[{family, standard, version, file, ruleCount, standards[{id, role: primary\|companion}], released, uncommitted}], standardsBlob, standards{<name>: {primary, companionByVersion, note}}, standardsProblem}` — every package the view's rules name (the rule's family crossed with each `(Name, Version)` of its `Standards`, parked rules left out, as the corpus generator discovers them), by file name `rules-<family>-<standard>-<version>.json`; `released` false for an unreleased family (DRAFT); `uncommitted` when its rules or its declaration differ from HEAD; `families` = the existing family directories the release rosters know (where a package can be created); `standards` = the entries of `rules-src/package-standards.json` in file order, with its `standardsBlob`; `standardsProblem` when the file cannot be read | 401 |
| `PUT /api/packages/standards` | `{branch, head, blob, standard, primary, companionByVersion?, create?{family, version}}` — sets **one standard's** entry of `rules-src/package-standards.json` (the file is keyed per standard: the entry declares the library standards of every family's and version's packages of it); `blob` as `GET /api/packages` read it (null when the branch has none); `create` = the New package wizard: the family must exist, the package must not | `{path, blob, branch, head, changed, affected[PackageInfo]}` — the file rewritten in its own format (key order, `_about` / the entry's `_note` kept, a new standard appended; a no-op leaves its bytes and answers `changed: false`); `affected` = the view's packages the entry declares, the created one first | 400 `BAD_REQUEST` (no `branch` / `head` / `standard` / `primary`), 400 `PACKAGE_INVALID{problems}` (an entry the packaging cannot load, a malformed product or version, a family the view does not have — a new family is a corpus change by hand), 401, 403 `READ_ONLY`, 409 `PACKAGE_EXISTS{file}` (a rule names the package already), 409 `STALE` (branch, HEAD or the file's blob moved on) / `DEFAULT_BRANCH` / `TAG_VIEW`, 503 `WORKSPACE_BUSY` |
| `POST /api/packages/export` | `{packages[{family, standard, version}], includeDraft}` — at most 1000 packages; `includeDraft` false = the release shape (an unreleased family's package left out), true = every selected package | `200 application/zip`, `rules-<branch>-<short head>.zip`: `packages.json` naming exactly the exported packages, the package files and the corpus's `LICENSE` — the release shape **minus the `source/` bundle and without the `corpus` provenance key** (a trial export of a working tree has no corpus build to record); the `X-Export-Report` header carries `{packages, rules, excluded, excludedCount, parked, parkedCount, loadErrors, loadErrorCount}` as JSON (lists capped at 50, counts exact; schema `ExportSummary`) | 400 `BAD_REQUEST` (no `packages`, an entry lacking a field, too many), 400 `PACKAGE_INVALID{problems[{code, ruleId, file, message}], excluded, parked, loadErrors}` — any refusal the corpus build would fail on (an incomplete `Standards` entry, a rule the assembly refuses, an unknown family or package, two packages under one file name, nothing left to export, an unreadable rule or packaging input), a rule filed under another family's directory than its id's (`FAMILY_DIRECTORY`) or in a file named for another id (`RULE_FILE_NAME`), or two files naming one id (`DUPLICATE_RULE_ID`) — these three are the editor's export conventions, stricter than the corpus build, which keys a file by its id alone and lets a second file naming an id replace the first; the editor copies to the worker the selected families' directories and, of the others, only the files whose name or whose id (as the view's index knows it) is of a selected family, so a misfiled rule is refused, never silently dropped — or a package the engine cannot load (`LOAD_FAILED`), and no zip; 401, 409 `RUN_IN_PROGRESS` (one run or export at a time per user / anonymous client), 429 `RATE_LIMITED` (anonymous), 503 `RUN_BUSY` (decided before anything is copied), 503 `EXPORT_ABORTED{reason}` (the worker did not finish: `TIMEOUT`, `TOO_LARGE`, `WORKER_FAILED`, `INTERRUPTED`), 503 `WORKSPACE_BUSY` |

The read endpoints (`files`, `explorer`, `search`, `scenarios`, `related`, `engine/*`, `packages`,
`status`, and the buffer-in / answer-out POSTs `analyse`, `cdt/*`, `run`, `packages/export`) serve the session's
working tree (uncommitted changes included), else the anonymous snapshot when it is on (its HEAD;
an anonymous run or export runs on the anonymous pool), else `401 ANONYMOUS_READ_OFF` while anonymous read is
configured but serves nothing right now (the repository is not public, or no snapshot could be fetched yet), else
`401 UNAUTHENTICATED` — decided by the security chain before the body is read, by one method-aware matcher (a read
path under another method, and every session-only endpoint, answers `UNAUTHENTICATED` whatever the mode does). Every `401` of an endpoint that needs a session is `401 SESSION_EVICTED{mode,
reason}` once after the session limits ended that session (§"Session and CSRF"). While anonymous read is on, the read
endpoints (`GET /api/status` included) answer an ended session's cookie with the anonymous view, so a client reads the
eviction from `GET /api/session`. Every problem carries a `code`, Spring MVC's own included (`BAD_REQUEST`
for an unreadable body or a mistyped parameter, `NOT_FOUND`, `METHOD_NOT_ALLOWED`, …; `INTERNAL`
and `IO_FAILED` with a generic text — the log has the details); `GET /api/engine/schema` answers
`422 SCHEMA_INVALID` when the branch's schema file is not JSON. Content is UTF-8 text; `blob`
is the git blob id of the content. `GET /api/info` carries `engine{version, languageLevel,
storeAvailable, storeFormat, storeReason, runTimeoutSeconds, maxBufferBytes}` and
`GET /api/explorer` the branch's `rules-src/LANGUAGE-LEVEL` (`languageLevel`, null when the
branch declares none): the SPA's engine-version banner compares the two (O13).

## The engine behind it (phase 3)

- **One implementation.** `AuthoredRuleAssembler.assemble` reads the buffer and the docs sidecar
  with the package standards of the branch's `rules-src/package-standards.json` (the first
  `Standards` entry names the package, as the corpus generator files the rule); `RuleInsight`
  derives the fields and the scope universe over the metadata store; `ScenarioRunner.runText`
  judges a run with the confined `SidecarResolver`; `ScenarioReports` + `JsonReportWriter`
  write the report; `ViolationLocationCheck.toExpectations` proposes the expectations, rendered
  by `RuleTestCdt`'s own writer; `CdtDocument` splices the grid. Nothing here re-implements a
  verdict. The engine derives no `Sensitivity` for a parked rule (the gate drops it first), so a
  parked rule carries no `SENSITIVITY_UNDERIVABLE` and `RuleAnalyser` passes every diagnostic
  through unfiltered. A parked rule is never loaded, yet its derived fields, references and scope
  universe come from the same check read without its `Executability` (the engine's reading), its
  `Authorities` from the parked canonical node. A class variable (`--ENDTC`) lists the concrete
  ones (`AEENDTC`) whose prefix is an in-scope dataset.
- **The metadata store** (`editor.metadata-store`, else `CDISC_METADATA_STORE`, else
  `-Dcdisc.metadata.store` — the configured path, whether or not the file exists yet) is opened
  at startup and shared read-only; the run workers get its path. ⛔ CDISC Library content comes
  only from it — the pickle and the web API are read by the start-up seed alone, to write it. A
  store of another format is refused by the engine and the instance runs without one
  (`engine.storeAvailable=false`: scope completion empty, library tooltips absent, a scenario
  needing the Library fails with the engine's reason).
- **The start-up seed** (`StoreSeeding`, owner 2026-10-08): `editor.store.seed.type` =
  `GITHUB_PKL` (default; the pickles of the cdisc-rules-engine tag `editor.store.seed.pkl-tag`,
  default `v0.17.1`), `API` (the CDISC Library with `editor.store.seed.api-key` — never logged,
  never served) or `NONE`; environment `EDITOR_STORE_SEED_TYPE` / `_PKL_TAG` / `_API_KEY`. At
  start, in the BACKGROUND, the engine's own seeders (`PickleStoreSeeder`, `WebApiStoreSeeder`,
  as the coreJ CLI drives them) write the store when the file is absent, refused for an OLDER
  format, or was seeded by this instance (its seed record `<store>.seed.json`: type, tag,
  seededAt, source, complete) from another type or tag than configured, incompletely (a fetch
  failed: published only when no store was open, re-seeded at the next start; over an open store
  it is dropped; a complete seed is published whatever it drops, and when it no longer holds some
  of the open store's products a WARN names them and `engine.seedStatus` says so) or never
  recorded (a PENDING record: the process died after the move), or when
  the store was corrected under another errata register than this build's (its manifest's
  `errata-register` provenance line, which every seed records; none counts as another — a register
  change reaches a store only through a seed, R-N19 N19-M1). A store kept on another register — a
  re-seed that fails (the source unreachable, no API key) or does not replace it, a store mounted by
  hand, seeding `NONE` — keeps serving, and the start-up log WARNs the register it stays on. An OLDER
  format is re-seeded with or without a seed record; a NEWER format is never replaced; a store of
  the current format without a seed record is left alone (mounted by hand), and so is an
  unreadable one (a directory at the path included). One seed per store file: the seed holds
  `<store>.seed.lock` (another process holding it ⇒ no seed, the status says so); an interrupted
  seed's leftovers (`<store>.seed-staging-*`, `<store>.seed-scratch-*`) are swept under that lock
  on every start, `NONE` included. `engine.seeding` (true exactly while a seed runs) and
  `engine.seedStatus` (the last or ongoing seed's state — `seeding (API)…`, `seed failed (API): …`,
  `incomplete (API): …`; empty when there is nothing to say) report the seed whether or not a store
  is open; `engine.storeReason` keeps meaning "why there is no store". The service
  serves at once: until the seed is done `engine.storeReason` says `metadata store is being seeded
  (GITHUB_PKL v0.17.1)…` (a failure: its reason, the service runs on without a store); an open
  store being re-seeded for a changed source keeps serving meanwhile. The new store is written
  beside the final file, opened to prove it, moved over it atomically, then opened in place —
  without a restart; whatever was derived from the store (the corpus index's class map) is keyed
  by the store's generation, so nothing computed without it sticks. Force a re-seed: delete the
  store file and restart.
- **Codetables** (G-350, PLAN-corej-engine-sdtm-increment-gaps): `editor.store.seed.codetables-dir`
  (`EDITOR_STORE_SEED_CODETABLES_DIR`) names the folder of the CDISC codetable mapping files you
  downloaded (`<ID>_Codetable_Mapping_<yyyy-MM-dd>.xlsx`); every seed reads it into the store's
  codetables part, and its `codetables:` lines are logged as seed details. The folder is part of
  the seed's source: the seed record carries it (`codetablesDir`), so another folder, or none, re-seeds
  at the next start, and so does a configured folder whose part an older reader revision wrote.
  The SAME folder path is compared by its files: the store's part records the files it was read from
  (name and SHA-256, as the store's own codetable reader recognises them), and a folder whose
  recognised files differ from those — a file added, removed or replaced, or files in a folder that
  held none at the last seed — re-seeds at the next start too. A folder in step with the part stays
  (no re-seed loop), and so does a folder that cannot be read (WARNed; a seed would fail the same way).
  A part a NEWER build wrote (a higher reader revision, which this build reads as not seeded) is not
  compared with the folder and not re-seeded automatically (WARNed): two builds sharing the store
  would otherwise replace each other's part on every start.
  `engine.storeCodetables` on `/api/info` reports the part — `SEEDED`, `NOT_SEEDED`, `OUTDATED`,
  or `UNKNOWN` without a store — with `engine.storeCodetableEditions` (`<ID>@<yyyy-MM-dd>`).
  Keep earlier codetable editions in the folder: only editions dated on or before the bound CT
  apply. A failure naming the folder is served with the folder replaced by
  `<editor.store.seed.codetables-dir>` (never a server path).
- **Runs are child JVM workers** (§5.8.5): `RunWorker` reads the job on stdin and writes the
  report on stdout; `-Xmx editor.run.max-heap`, `-XX:+ExitOnOutOfMemoryError`, killed past
  `editor.run.timeout` (`ABORTED TIMEOUT`; an interrupted run answers `ABORTED INTERRUPTED`); at most `editor.run.max-concurrent` at once and
  `editor.run.max-queued` waiting up to `editor.run.queue-wait` (`503 RUN_BUSY`); one run at a
  time per user or anonymous client (`409 RUN_IN_PROGRESS`); anonymous clients
  `editor.run.anonymous-runs-per-minute` (`429 RATE_LIMITED`) and a pool of their own
  (`anonymous-max-concurrent` 1, `anonymous-max-queued` 2, `anonymous-timeout` 20 s) — never an
  author's worker; an anonymous package export runs in that pool under
  `editor.run.anonymous-export-timeout` (60 s: a whole-corpus export takes ~20–25 s; while it holds
  the one anonymous worker, an anonymous run queued behind it longer than `queue-wait` answers
  `503 RUN_BUSY`), a signed-in one under `editor.run.timeout`; a report above `editor.run.max-report-bytes` kills the worker
  (`ABORTED TOO_LARGE`); analysed and run buffers above `editor.limits.max-buffer-bytes` answer
  `413 TOO_LARGE`. The job is fed from a thread of its own, so the timeout counts from the
  worker's start; the worker inherits only `PATH`, the temp, locale and time-zone variables, and
  halts itself when the server that started it is gone or it outlived the timeout by 15 s. ⚠ It
  runs under the server's uid (a separate uid would isolate more; not done). The worker's class path is
  `editor.run.classpath`, else the bundle's `lib/*` under the launcher (`bootstrap.dir`), else
  this JVM's. A run never touches the workspace: the scenario's suite directory (its sidecars)
  is exported into a scratch tree under `<workspace-root>/.runs/`, the buffer is written where
  the file is or would be, the resolver is rooted at the exported suites tree — a `../`,
  absolute or symlinked sidecar has nothing to reach and the engine refuses it (§5.8.6, tested
  end to end). A read-only user and an anonymous reader run exactly like a writer (O12).
- **The semantic search index** assembles every check of the view once (3 461 rules in
  1.7–3.2 s measured 2026-10-06), cached per HEAD + the content hash of the uncommitted check,
  docs and scenario files; the related-rules `CorpusIndex` comes from the same build. One build
  per view however many requests ask (single-flight), OUTSIDE the workspace lock (the HEAD
  snapshot with the changed files laid over it), and incremental: with an index of the same HEAD
  cached, only the rules whose files changed are assembled again.
- **Jackson:** the engine speaks Jackson 2, Spring Boot 4 speaks Jackson 3; nodes cross by text
  (`engine/Json`), never by reference.

## Building and running

Shaped like `cumba-oss-corej-rest`: Spring Boot BOM 4.1.1 (no parent), Java 25, the full gate stack
(no `ban-oss-twins`: this twin depends on the `cumba-oss-*` engine). A client leaf — never in `build_order.txt`, nothing consumes it:

```bash
mvn -o verify                                            # tests, PMD/SpotBugs reports, javadoc gate
mvn -o verify -Dspotbugs.failOnError=true -Dpmd.failOnViolation=true -Dspotless.check=true
```

Tests run against local bare repositories and a fake forge; no test reaches a real forge or the
real user home (`user.home` is redirected to `target/test-home`, guarded by
`HomeStaysCleanExtension`). There is no Mockito.

A developer run straight from the build output, after `mvn package`:

```bash
java -cp "target/classes:target/libs/*" net.cumba.corej.editor.RuleEditorApplication \
    --editor.repository.url=https://github.com/cumba-oss/cumba-oss-corej-rules.git \
    --editor.workspace-root=./workspaces
```

(Browse it at `http://localhost:…`: the `Secure` cookie travels to `localhost` over plain HTTP in
Chrome and Firefox. A forge without TLS needs `--editor.repository.allow-http=true`.)

Configuration keys and their meaning: [`src/main/resources/application.yaml`](src/main/resources/application.yaml).

## Building `main`

On `main` the version is a `-SNAPSHOT`, and so is every sibling `cumba-oss-*`
artifact it depends on. Each sibling publishes its snapshot to the Central
Portal snapshot repository on every push to its `main`. The poms deliberately
name no snapshot repository, so a clone that has not built the siblings itself
needs a settings file that adds it (the same one CI writes):

```xml
<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"
          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.2.0 https://maven.apache.org/xsd/settings-1.2.0.xsd">
  <profiles>
    <profile>
      <id>central-portal-snapshots</id>
      <repositories>
        <repository>
          <id>central-portal-snapshots</id>
          <url>https://central.sonatype.com/repository/maven-snapshots/</url>
          <releases><enabled>false</enabled></releases>
          <snapshots><enabled>true</enabled></snapshots>
        </repository>
      </repositories>
    </profile>
  </profiles>
  <activeProfiles>
    <activeProfile>central-portal-snapshots</activeProfile>
  </activeProfiles>
</settings>
```

```bash
mvn -gs central-snapshots.xml clean install
```

`-gs` replaces only the Maven installation's global settings; your
`~/.m2/settings.xml` still applies. Alternatively install the siblings locally,
in order: commons → formats → datatable → swingx-msp → corej. A release build
(a tag) never needs this: it depends on released versions from Maven Central
only. Central deletes snapshots after 90 days.

## Container image

CI publishes **`docker.io/p300/corej-rule-editor-rest`** to Docker Hub, for linux/amd64 and linux/arm64. The
`publish-image` job of `.github/workflows/ci.yml` builds [`Dockerfile.runtime`](Dockerfile.runtime)
from the release zip the build job produced — the zip's bundle (top-level directory stripped) under
a JRE — so the image carries the release's bytes and no Maven runs inside the image build.

| pushed by      | tags                                                                                             |
| -------------- | ------------------------------------------------------------------------------------------------ |
| a tag `vX.Y.Z` | `X.Y.Z` and `latest` — `latest` only ever means a release                                        |
| a push to main | `X.Y.Z-SNAPSHOT`, the pom's `<revision>` (moves with main), and `sha-<short commit>` (immutable) |

The self-building `Dockerfile` and `docker-compose.yml` stay for local builds from the sources
(the web repo's `DOCKER.md`); the two runtime stages are kept in step.

## Running the distribution

`mvn package` also assembles the runnable bundle, `target/cumba-oss-corej-rule-editor-rest-<version>.zip`
(and the same tree exploded under `target/…/`), shaped like `cumba-oss-corej-rest`'s:

```
cumba-oss-corej-rule-editor-rest-<version>/
├── cumba-oss-corej-rule-editor-rest.jar    the cumba-oss-bootstrap launcher (java -jar this)
├── cumba-oss-corej-rule-editor-rest.conf   its sidecar: JVM + launcher config, the classpath
├── run.sh   run.bat
├── config/application.yaml             the EXTERNAL Spring config — the repository, forge,
│                                       workspace root, port, cookie flags, CORS (README there)
├── THIRD-PARTY.txt                     the third-party licence list (license:add-third-party)
├── third-party/<g>/<a>/<v>/            the dependencies' NOTICE / LICENSE texts
└── lib/                                this jar + every runtime dependency
```

The third-party list is regenerated by every build from the resolved dependencies' POMs
(`license:add-third-party` with `force`; PLAN-corej-engine-sdtm-increment-gaps U2-64: the metadata store's
spreadsheet reader brought Apache POI and its transitive set into the bundle). The texts sit
under `third-party/<groupId as a path>/<artifactId>/<version>/`: whatever NOTICE / LICENSE files a
jar's `META-INF` carries (every case spelling), and — for the jars that carry none — the licence
texts this repository keeps in `src/license/third-party/` (BSD, MIT, EPL/EDL …; its `SOURCES.txt`
names each text's origin), plus one copy of the Apache License 2.0 (`third-party/LICENSE-Apache-2.0.txt`)
for the Apache-licensed jars that ship no text. The `verify-third-party-staged` enforcer execution
asserts the exploded bundle: Apache POI's transitive set listed, POI's NOTICE and the Apache copy
staged, and a text for every listed artifact under a licence other than Apache's — a version bump
of such a jar turns the build red until its text is checked and moved to the new version's
directory. POI logs through `log4j-api`, whose provider here
is Spring Boot's `log4j-to-slf4j`, so no *"could not find a logging provider"* line prints.

`./run.sh --editor.repository.url=…` (arguments go to Spring; `COREJ_CONFIG_DIR` points the
external config elsewhere). The plain jar in `lib/` has no `Main-Class` and is not runnable on its
own. No corpus directory is shipped: the rules come from git, per user.

### The three deployment shapes (PLAN-rule-editor §4.2)

1. **Bundled** — the SPA inside this jar, served at `/` on the same origin:
   `mvn -Pbundle-web clean package -Dweb.dist.dir=../cumba-oss-corej-rule-editor-web/dist`
   (build the SPA first: `npm ci && npm run build` there). The default build is **API-only**.
   The SPA's **brand** (its look: `brands/README.md` in the web repo) is served as `/brand/` by
   `BrandResourceConfig`: `EDITOR_BRAND_NAME=<name>` selects it (`neutral` by default, `p300`
   ships; ⚠ `EDITOR_BRAND` is not the variable — it names the `editor.brand` object, selects
   nothing, and the service refuses to start on it rather than silently serving `neutral`), looked up under `editor.brand.directory` first (`config/brands/` of the bundle, or
   `EDITOR_BRAND_DIRECTORY`; `/etc/rule-editor/brands/<name>` in the container) and then among
   the brands packaged with the SPA. An unknown or invalid name **fails start-up** naming the
   available ones. API-only builds serve no `/brand/`.
2. **Two apps behind a reverse proxy** — the SPA served as static files, `/api`, `/v3/api-docs`
   and `/swagger-ui*` forwarded here; the browser still sees one origin. The web repo's
   `docker/nginx.conf` is the reference. Sibling subdomains of one site also work, the SPA calling
   this API directly (its nginx image's `API_BASE_URL`, the web repo's `DOCKER.md`): list the SPA's
   origin in `editor.cors.allowed-origins` and set **no** `server.servlet.session.cookie.domain` —
   the API's host-only session cookie rides on the SPA's same-site credentialed requests
   (`SameSite=Lax`), and a cookie domain would send the forge token's session to every host of the
   site.
   ⛔ Cross-site is not supported (`SameSite=Lax` cookie, session-bound CSRF token).
3. **`docker-compose.yml`** — `rule-editor-rest` (this `Dockerfile`, a multi-stage build FROM
   THE SOURCES: Maven inside the image, resolving from Maven Central — enough for a release; the
   `cumba-oss-*` development snapshots `main` pins between releases are not on Central and need a
   `settings.xml` naming a repository that serves them, as the optional build secret
   `maven_settings` (the `Dockerfile`'s header); `workspaces` and `metadata-store` volumes) + `rule-editor-web` (the web repo's nginx;
   `BRAND=<name>` selects its brand, passed through as `${BRAND:-neutral}`).
   `docker compose up --build` is the whole build (the web repo's `DOCKER.md`); the same recipe runs
   for the internal twin on rootless Podman since 2026-10-08; this image has not been started yet. The metadata store is a FILE in the `metadata-store`
   volume (`metadata-store.zip`, the engine's store format 5) that the service seeds itself on
   the first start (`EDITOR_STORE_SEED_TYPE` `GITHUB_PKL` by default, `EDITOR_STORE_SEED_PKL_TAG`
   `v0.17.1`, `EDITOR_STORE_SEED_API_KEY` for `API`) — see the compose file's header; the run workers' memory is
   `EDITOR_RUN_MAX_HEAP` × `EDITOR_RUN_MAX_CONCURRENT` on top of `JAVA_OPTS`. Secure by default
   (security review M3): the nginx port is published on `127.0.0.1` only and the cookie is
   `Secure` — put a TLS-terminating proxy in front to serve other machines; `COOKIE_SECURE=false`
   is a trial opt-out for a throw-away instance only. `EDITOR_TRUSTED_PROXIES` (by default exactly the
   compose network's pinned subnet, `172.28.40.0/24` — change both together) makes the per-client
   limits count clients, not nginx. ⚠ A client inside a trusted block cannot be told from a proxy
   (it could forge `X-Forwarded-For` for a fresh limit key per request), so never trust a wider
   range; the network's gateway is inside the block, so the TLS proxy on the host must append
   the real client to `X-Forwarded-For`. The SPA's nginx must accept bodies up to `editor.limits.max-request-bytes` (4 MiB by
   default).

### The smoke test

`src/test/smoke.sh <exploded bundle>` starts the bundle from an unrelated directory, against
`src/test/smoke-forge.py` — a python fake Gitea whose git half is `git http-backend` as CGI — and
does what the SPA does: login (expects `EDIT`, which proves the identity, repository and
receive-pack probes and the clone over HTTP), explorer, new branch, open, save with the stamp, read
back, commit, push — then reads the commit out of the fixture's bare repository. CI runs it after
`install`. Since phase 3 it also analyses the edited rule and runs it against the seeded
scenario in a child worker started from the bundle's `lib/*` — with no metadata store (the
bundle's store file is absent and `editor.store.seed.type` is `NONE`, so the smoke stays offline;
the analysis reports `storeAvailable=false`).
