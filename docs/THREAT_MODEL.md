# Threat model

AegisFlow accepts workflow graphs and operator commands from browser users. PostgreSQL owns identities, immutable workflow versions, executions, attempts and audit history. A deployment also trusts its control plane, worker processes, database administrator and host administrator. The protected assets include workflow definitions, tenant activity, live leases, worker credentials, session tokens and the availability of execution capacity.

## Trust boundaries

| Boundary | Data and decision |
| --- | --- |
| Browser → control plane | An opaque, expiring session cookie identifies a tenant membership. The service reloads its role and tenant on authenticated requests. Browser input cannot select an arbitrary tenant for an operation. |
| Operator → workflow engine | A validated definition contains typed, bounded tasks and directed edges. The control plane stores a version snapshot for each run. Execution commands are checked against the current role and persisted state. |
| Worker → control plane | Independently running workers use a deployment credential on an internal API. Lease epochs distinguish attempts when a worker disconnects or a completion arrives late. |
| Control plane → PostgreSQL | JDBC parameter binding separates values from SQL. Ownership constraints and scope checks protect user reads and writes. Applications and migrations use trusted database access. |
| Telemetry → operators | Read models, audit records, logs, structured errors and metrics have different audiences. Cluster-wide scrape access belongs inside the deployment. |

## Threats and mitigations

| Threat | Protection | Residual exposure |
| --- | --- | --- |
| Reading or changing another workspace’s records | Controllers derive tenant identity from the session. Repositories verify ownership before resolving a definition, run or event history. Foreign resource lookups fail without returning the record. | PostgreSQL queries implement logical isolation. Database administrators retain cross-tenant access. Every new query or stream requires an ownership test. |
| Escalating a role through the browser | Spring Security separates authenticated user and worker routes. Service-level role checks authorize workspace actions and tenant membership management. | All members of a tenant can see data allowed by their role. Tenant administrators are highly privileged within that workspace. |
| Session theft or reuse | Secure random bearer cookies have a short server-side expiry. Session storage retains the SHA-256 digest. HttpOnly limits script access and SameSite=Strict constrains cross-site cookie use. Logout invalidates the database session. | A stolen live token grants its current membership until expiry or revocation. TLS and the Secure cookie setting are required outside loopback development. |
| Unwanted cross-origin mutation | State-changing requests require JSON. Browser-simple form content types are rejected. The same-origin frontend uses cookies and the deployment does not grant credentialed cross-origin access. | A same-origin script can submit authorized requests. Same-origin routing and the frontend content policy remain deployment boundaries. |
| Unsafe task input or resource exhaustion | Typed handler registry, bounded names/graphs, cycle detection, task resource limits, lease checks and tenant execution quotas constrain submissions. Rate limits protect entry and API routes. | JSON decoding consumes resources before semantic validation. Set a transport body limit, connection timeouts and container limits. Verify rate-limit keys behind a reverse proxy. |
| Compromised or stale worker | A separate authenticated protocol gates worker actions. The engine checks the current lease/fence on attempt updates and limits transitions to running work. | The deployment credential authenticates the worker fleet as a trust domain. A compromised worker is an incident requiring credential rotation. Add per-worker credentials or mTLS for independently administered machines. |
| Sensitive material in output or telemetry | The local handler model requires no external API secrets. Browser responses are tested for credential fields and lease tokens. Structured errors omit exception traces. The metrics scrape endpoint rejects browser credentials. | Operator-authored names and identifiers appear in history. Keep secrets out of these fields and restrict database backups, logs and telemetry storage. |
| Abusing failure injection | Lab actions belong to a locally enabled demo workspace and an authorized role. The engine records the injected event and applies the real lease recovery path. | Public demo provisioning consumes database space and scheduler capacity. Disable the demo entry point in production and define workspace expiration for any shared demo. |

## Workspace roles

The execution path is designed for separation of duties. A designer saves a version, an operator submits a run, an approver releases its approval gate, and a viewer inspects the resulting history. A designer can also launch a definition. Operators control pause, resume and cancellation. Tenant administrators can manage members and perform these workflow actions. The initial platform administrator is provisioned through deployment configuration. Workspace membership creation supports tenant-scoped roles and rejects assignment of the platform role.

The regression suite creates genuine users for each of the four specialized roles inside one disposable workspace. It checks that these users can read the same workflow, that only the authorized roles can perform the corresponding mutations, and that membership provisioning remains an administrator action.

## Secret lifecycle

The session token contains 32 random bytes, uses a cookie lifetime of 30 minutes and has a matching expiry row in PostgreSQL. Rechecking the membership when processing each request ensures an updated role is effective for subsequent requests. BCrypt hashes provisioned passwords at cost 12. The application enforces its password size limit in UTF-8 bytes. A generated demo identity has no reusable password.

The worker credential is independent of user sessions. Keep worker secrets and database passwords in separate mount paths with only the required identities granted read access. Rotate a worker credential by draining active attempts, provisioning the new value on the control plane and workers, then restarting the processes. In-flight work may be recovered under a new lease after downtime. Restore tests must cover the database records governing leases, identities and sessions. After a restore from an untrusted or old snapshot, revoke restored sessions before accepting operator traffic.

## Deployment assumptions

Use HTTPS at the edge and keep PostgreSQL, internal worker routes and metrics scrapes on a private network. Distribute high-entropy database and worker credentials through a secret store or restricted files. Disable demo provisioning and local cleartext cookie settings for shared deployments. Limit application and database privileges, restrict backups and document restoration and credential rotation. These operating controls require verification in the environment where AegisFlow will run.

Trace logins, workflow edits, role changes, execution commands and lab actions through tenant audit and run events. A database administrator can modify these tables. Systems requiring tamper-evident records need an independent append-only sink with its own retention policy.

## Regression checks

Start a disposable local control plane with demo workspaces enabled and run:

```sh
python tests/security_boundaries.py --url http://127.0.0.1:8090
```

The suite creates isolated tenants and exercises the real JSON endpoints. It checks ownership on direct reads and writes, filtered collections, session attributes, session revocation, worker metrics access, graph limits and credential-free browser projections. It includes denied browser content types and a cross-origin CORS preflight. The fixture leaves synthetic records in the local test database for inspection. The suite prints status and assertion names while keeping session cookies and generated passwords out of console output.

### Verified run

On December 1, 2026 the Python suite ran against the loopback Spring Boot control plane and PostgreSQL. **13 tests passed in 4.473 seconds.** The viewer read a run that a designer defined, an operator launched and an approver released. A separate tenant received HTTP 404 for direct foreign resource mutations and reads. Its event stream emitted its own execution. Reusing a logged-out cookie returned HTTP 401. The run used cleartext loopback, so the HTTPS-only Secure-cookie assertion is exercised when the same suite is run against a TLS origin.

The suite exercises application-layer authorization. Fleet credential compromise, host security, backup restoration, deployment TLS termination and enforcement of multi-instance rate limits require separate operational verification.
