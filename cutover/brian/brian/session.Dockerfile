# brian's session image: nido's release (BASE, passed by nido) with brian's toolchain on top.
# Built by nido on a session's first up and again whenever this file or the release changes.
ARG BASE
FROM ${BASE}
ARG TARGETARCH
ARG NODE_VERSION=24.14.0
ARG CLJFMT_VERSION=0.16.4
USER root
# Every download is asked for again while its server answers 503 or not at all: curl by its flags, eight
# times over about four minutes; apt by the release's own configuration.
# JDK 25: brian's code calls JDK 22+ API (InetAddress/ofLiteral); the release runs on 21
COPY --from=eclipse-temurin:25-jdk-noble /opt/java/openjdk /opt/java/jdk25
ENV JAVA_HOME=/opt/java/jdk25 PATH=/opt/java/jdk25/bin:$PATH
# node 24 (brian's package.json requires >= 24.14.0), in place of the release's node. nido's classic
# builder passes TARGETARCH (the base image's arch); where a builder passes none, the image's own
# dpkg names it — never a default, which would put x86-64 tools on an arm64 runtime.
RUN TARGETARCH="${TARGETARCH:-$(dpkg --print-architecture)}" \
 && case "$TARGETARCH" in arm64) a=arm64;; *) a=x64;; esac \
 && curl --retry 8 --retry-connrefused --connect-timeout 30 -fsSL -o /tmp/node.txz "https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-$a.tar.xz" \
 && tar -xJf /tmp/node.txz -C /usr/local --strip-components=1 && rm -f /tmp/node.txz \
 && node --version
# cljfmt, for `jj fix`
RUN TARGETARCH="${TARGETARCH:-$(dpkg --print-architecture)}" \
 && case "$TARGETARCH" in arm64) a=aarch64;; *) a=amd64-static;; esac \
 && curl --retry 8 --retry-connrefused --connect-timeout 30 -fsSL "https://github.com/weavejester/cljfmt/releases/download/${CLJFMT_VERSION}/cljfmt-${CLJFMT_VERSION}-linux-$a.tar.gz" \
    | tar -xz -C /usr/local/bin cljfmt || echo "cljfmt ${CLJFMT_VERSION} has no linux-$a build: jj fix will not format"
# PostgreSQL 18's client from PGDG: a staging
# dump (pg_dump 17+, archive 1.16) is restored into the template by `nido service:refresh :project
# brian pg :dump <path>`, which the release's Ubuntu client (16) cannot read.
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates \
 && install -d /usr/share/postgresql-common/pgdg \
 && curl --retry 8 --retry-connrefused --connect-timeout 30 -fsSL -o /usr/share/postgresql-common/pgdg/apt.postgresql.org.asc https://www.postgresql.org/media/keys/ACCC4CF8.asc \
 && echo "deb [signed-by=/usr/share/postgresql-common/pgdg/apt.postgresql.org.asc] https://apt.postgresql.org/pub/repos/apt noble-pgdg main" > /etc/apt/sources.list.d/pgdg.list \
 && apt-get update && apt-get install -y --no-install-recommends postgresql-client-18 \
 && rm -rf /var/lib/apt/lists/* \
 && pg_restore --version | grep -q ' 18\.'
# yt-dlp, for video-URL ingest (brian shells out to it on PATH); pandoc is document-service's
RUN apt-get update && apt-get install -y --no-install-recommends python3-venv ffmpeg \
 && rm -rf /var/lib/apt/lists/* \
 && python3 -m venv /opt/yt-dlp && /opt/yt-dlp/bin/pip install -q yt-dlp \
 && ln -s /opt/yt-dlp/bin/yt-dlp /usr/local/bin/yt-dlp
# The Playwright MCP servers brian's :qa :browser runs (its projects.edn :mcp-servers), at the version
# the host entry pinned, and the browsers they drive — Chromium, Firefox and WebKit, at the revisions
# that version's Playwright expects, with their system libraries — so a session or a unit's turn
# starts them with nothing to fetch. The browsers are the image's, read-only, for any user.
ARG PLAYWRIGHT_MCP_VERSION=0.0.85
ENV PLAYWRIGHT_BROWSERS_PATH=/opt/ms-playwright
RUN npm install -g @playwright/mcp@${PLAYWRIGHT_MCP_VERSION} \
 && pw="$(npm root -g)/@playwright/mcp/node_modules/playwright/cli.js" \
 && { [ -f "$pw" ] || pw="$(npm root -g)/playwright/cli.js"; } \
 && node "$pw" install --with-deps chromium firefox webkit \
 && chmod -R a+rX /opt/ms-playwright \
 && command -v playwright-mcp \
 && npm cache clean --force && rm -rf /var/lib/apt/lists/*
# brian's Clojure dependencies live on the clutch's cache volume, shared by every session and Job
# of the clutch: Maven jars in its m2, git libs in its gitlibs. nido sets CLJ_CONFIG itself in every
# session and Job container (/opt/nido/work-clojure, the release's config with Maven on the cache
# volume and its :fukan alias), so this image sets none.
# The clutch's git config, on the cache volume (git ignores it where absent): where the clutch is
# given a way to read brian's private dependencies (brian-study/*) — a credential helper, or
# mirrors — it is configured there, not in this image.
ENV GITLIBS=/nido/cache/gitlibs GIT_CONFIG_GLOBAL=/nido/cache/gitconfig
# brian's scripts take the token its CI images are built with from a file (DOCKER_GIT_TOKEN_FILE). A login
# shell, which runs every project command, has it: written once in the container's own memory, for its
# user alone, from the token the container was started with. Without one there is no file and no variable.
RUN printf '%s\n' \
 'if [ -n "$NIDO_GITHUB_TOKEN" ] && [ -z "$DOCKER_GIT_TOKEN_FILE" ]; then' \
 '  DOCKER_GIT_TOKEN_FILE="/dev/shm/git-token-$(id -u)"' \
 '  [ -s "$DOCKER_GIT_TOKEN_FILE" ] || (umask 077; printf %s "$NIDO_GITHUB_TOKEN" > "$DOCKER_GIT_TOKEN_FILE.$$" && mv "$DOCKER_GIT_TOKEN_FILE.$$" "$DOCKER_GIT_TOKEN_FILE")' \
 '  export DOCKER_GIT_TOKEN_FILE' \
 'fi' > /etc/profile.d/brian-git-token.sh
