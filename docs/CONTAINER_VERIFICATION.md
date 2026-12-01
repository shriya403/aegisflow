# Container verification

## Managed Linux runner

Docker Engine 29.9.2 and Compose 2.40.3 ran against the local rootless Docker socket. The daemon used the VFS storage driver on a shared 7.9 GiB filesystem. The isolated verification project used API port 8390 and reserved UI port 3300. Its PostgreSQL data and generated secret volumes were initially empty. The host verification database remained on port 55432.

The shipped Compose configuration passed `docker compose config --quiet`. Building the backend with the checked-in multi-stage Dockerfile downloaded the official Maven and Java runtime images. Docker failed to register an extracted Maven JDK layer with **no space left on device** before executing the Maven build. The full clean-source image build on this runner therefore remains unverified. VFS creates independent filesystem copies for layers and containers. Free space at the start of the experiment was 4.2 GiB.

## Runtime-stage checks

A session-local build copied the Maven-built backend and worker JARs into the repository's unchanged Eclipse Temurin 21 JRE Alpine runtime stages. Only the artifact copy source changed from the Maven build stage to locally compiled JARs. The isolated Compose project used these image tags with the repository's PostgreSQL image, generated secrets, network, volumes, commands, worker identities and role configuration.

The init container exited successfully on fresh volumes. PostgreSQL became healthy, the backend applied Flyway migrations and served a healthy Actuator response. Both worker processes registered with capacity four and passed their health checks. The API created a new demo session with five seeded workflows. The six-node data engineering ETL workflow reached SUCCEEDED with all six tasks succeeding on their first attempt. Persisted attempts recorded both atlas-01 and atlas-02.

The initial container health probe attempted to reach its own loopback URL via an injected HTTP proxy. Direct access returned UP. Disabling proxy use on the loopback wget check fixed Compose health detection. The repository includes this change for backend and frontend health checks.

## Production frontend and restart test

A second test started with another set of empty volumes and the V2 backend JAR. The production frontend bundle and repository Nginx configuration were copied into the shipped Nginx Alpine runtime stage. Local files staged for this image used standard world-readable static asset permissions. The control plane, PostgreSQL, Nginx, atlas-01 and atlas-02 all reported healthy together. The Flyway history table recorded successful application of versions 1 and 2.

A Chromium client loaded the landing page from Nginx on port 3300 and opened the demo workspace. It received successful same-origin responses for authentication, workflow listing, workflow launch, the event stream, execution listing, metrics and workers. Browser instrumentation recorded zero uncaught JavaScript exceptions and zero Content Security Policy errors during this flow.

A separate client used the Nginx API proxy to run the six-task ETL to completion. The verification then stopped PostgreSQL, the control plane and both workers, started them again in dependency order, and reused its existing session cookie. The same execution was still successful, and all six node identifiers, attempt numbers and worker assignments matched their values before the restart.

The optional observability profile passed Compose configuration validation. The verification left its Prometheus, Grafana and collector containers for a larger runner. The two test projects, their synthetic volumes, the three temporary application image tags and their build caches were removed after verification.
