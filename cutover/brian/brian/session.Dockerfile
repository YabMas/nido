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
# What a person, or an agent, has at hand in a session: archives, a look at files, processes and the network,
# an editor, a compiler with its headers.
RUN apt-get update && apt-get install -y --no-install-recommends \
      zip unzip zstd less file lsof iproute2 dnsutils netcat-openbsd vim-tiny nano fzf make gcc libc6-dev \
      gettext-base strace htop \
 && rm -rf /var/lib/apt/lists/*
# The tools brian's checks and its agents call. cljfmt (for `jj fix`) at the version its .mise.toml pins;
# clj-kondo, allium and shellcheck at the versions and with the sums its ci/Dockerfile.ci pins: bump them
# together. Each is fetched for the runtime's own architecture, and one that is not there, or is not
# the file that was pinned, ends the build: a session never starts without it unsaid.
ARG CLJFMT_SHA256_arm64=15ea231fd36d2bb9eff904b065aa19167e2bcc48372208bbca81ffc7f24e083b
ARG CLJFMT_SHA256_amd64=58466729a374f773d02a810e1c53a524c63dc00796573549785d1d7f6a283c7a
ARG CLJ_KONDO_VERSION=2026.12.07
ARG CLJ_KONDO_SHA256_arm64=a7f3b2572906740bc6522d7b9fb3ec39880c7d1ecf2497611d2fec3c7d0384dd
ARG CLJ_KONDO_SHA256_amd64=017d945ab796fc47b72a155d3dd4d5d5377f898d2582a77c356d2a229239138f
ARG ALLIUM_VERSION=3.10.0
ARG ALLIUM_SHA256_arm64=1674e45c0d7e4f8853ed734e089f7060dd5223bec2562b19f1cdbb8a8a790963
ARG ALLIUM_SHA256_amd64=d5c8d98bd3f49e6889b9cb8e0bfccb1474e20bbbe243f8a6b329f32a6d39f1aa
ARG SHELLCHECK_VERSION=0.11.0
ARG SHELLCHECK_SHA256_arm64=68a8133197a50beb8803f8d42f9908d1af1c5540d4bb05fdfca8c1fa47decefc
ARG SHELLCHECK_SHA256_amd64=b7af85e41cc99489dcc21d66c6d5f3685138f06d34651e6d34b42ec6d54fe6f6
RUN TARGETARCH="${TARGETARCH:-$(dpkg --print-architecture)}" && cd /tmp \
 && case "$TARGETARCH" in \
      arm64) f=aarch64 k=aarch64 u=aarch64 fs=$CLJFMT_SHA256_arm64 ks=$CLJ_KONDO_SHA256_arm64 as=$ALLIUM_SHA256_arm64 ss=$SHELLCHECK_SHA256_arm64;; \
      amd64) f=amd64-static k=amd64 u=x86_64 fs=$CLJFMT_SHA256_amd64 ks=$CLJ_KONDO_SHA256_amd64 as=$ALLIUM_SHA256_amd64 ss=$SHELLCHECK_SHA256_amd64;; \
      *) echo "no builds of brian's tools are pinned for $TARGETARCH"; exit 1;; esac \
 && curl --retry 8 --retry-connrefused --connect-timeout 30 -fsSL -o cljfmt.tgz "https://github.com/weavejester/cljfmt/releases/download/${CLJFMT_VERSION}/cljfmt-${CLJFMT_VERSION}-linux-$f.tar.gz" \
 && curl --retry 8 --retry-connrefused --connect-timeout 30 -fsSL -o kondo.zip "https://github.com/clj-kondo/clj-kondo/releases/download/v${CLJ_KONDO_VERSION}/clj-kondo-${CLJ_KONDO_VERSION}-linux-$k.zip" \
 && curl --retry 8 --retry-connrefused --connect-timeout 30 -fsSL -o allium.tgz "https://github.com/juxt/allium-tools/releases/download/v${ALLIUM_VERSION}/allium-$u-unknown-linux-gnu.tar.gz" \
 && curl --retry 8 --retry-connrefused --connect-timeout 30 -fsSL -o shellcheck.tgz "https://github.com/koalaman/shellcheck/releases/download/v${SHELLCHECK_VERSION}/shellcheck-v${SHELLCHECK_VERSION}.linux.$u.tar.gz" \
 && printf '%s  %s\n' "$fs" cljfmt.tgz "$ks" kondo.zip "$as" allium.tgz "$ss" shellcheck.tgz | sha256sum -c - \
 && tar -xzf cljfmt.tgz -C /usr/local/bin cljfmt && unzip -q kondo.zip clj-kondo -d /usr/local/bin \
 && tar -xzf allium.tgz -C /usr/local/bin allium \
 && tar -xzf shellcheck.tgz -C /usr/local/bin --strip-components=1 "shellcheck-v${SHELLCHECK_VERSION}/shellcheck" \
 && rm -f cljfmt.tgz kondo.zip allium.tgz shellcheck.tgz \
 && cd /usr/local/bin && chown root:root cljfmt clj-kondo allium shellcheck && chmod 0755 cljfmt clj-kondo allium shellcheck \
 && cljfmt --version && clj-kondo --version && allium --version && shellcheck --version
# clj-paren-repair, from the source the release has its clj-nrepl-eval from, with the cljfmt pinned above, so
# that it formats as `jj fix` does. Its files fetch their libraries as they start (their first two lines):
# here those are in its jar, and the lines are taken out.
RUN d=/tmp/paren && mkdir -p $d && cp -R /opt/nido/tools/clj-nrepl-eval/src $d/src && cd $d \
 && sed -i 1,2d src/clojure_mcp_light/hook.clj src/clojure_mcp_light/paren_repair.clj \
 && ! grep -rq add-deps src/clojure_mcp_light \
 && t=1 && until clojure -Srepro -Sdeps "{:mvn/local-repo \"$d/m2\" :paths [\"src\"] :deps {dev.weavejester/cljfmt {:mvn/version \"${CLJFMT_VERSION}\"} parinferish/parinferish {:mvn/version \"0.8.0\"}}}" -Spath > /dev/null; \
      do [ $t -lt 6 ] || exit 1; sleep $((t*10)); t=$((t+1)); done \
 && bb -cp "src:$(find $d/m2 -name '*.jar' | grep -vE '/org/clojure/(clojure|spec.alpha|core.specs.alpha)/' | paste -sd: -)" \
      uberjar /usr/local/lib/clj-paren-repair.jar -m clojure-mcp-light.paren-repair \
 && printf '#!/bin/sh\nexec bb /usr/local/lib/clj-paren-repair.jar "$@"\n' > /usr/local/bin/clj-paren-repair \
 && chmod 0755 /usr/local/bin/clj-paren-repair && chmod 0644 /usr/local/lib/clj-paren-repair.jar \
 && cd / && rm -rf /tmp/paren && printf '(defn a [x]\n  (inc x)\n' > /tmp/t.clj && clj-paren-repair /tmp/t.clj \
 && [ "$(cat /tmp/t.clj)" = "$(printf '(defn a [x]\n  (inc x))')" ] && rm -f /tmp/t.clj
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
 && ln -s "$(ls -d /opt/ms-playwright/chromium-*/chrome-linux*/chrome)" /opt/ms-playwright/chromium \
 && test -x /opt/ms-playwright/chromium \
 && npm cache clean --force && rm -rf /var/lib/apt/lists/*
# agent-browser, at the version brian's host runs, on the Chromium above: its own binary for this
# architecture with the skills it hands out, and none of the package's binaries for other systems.
ARG AGENT_BROWSER_VERSION=0.32.3
ARG AGENT_BROWSER_SHA256=0204437689dd5c164fd06327df5c896fb122858ef7cfe8afbc2bf650c7b2ed64
ENV AGENT_BROWSER_EXECUTABLE_PATH=/opt/ms-playwright/chromium
RUN TARGETARCH="${TARGETARCH:-$(dpkg --print-architecture)}" \
 && case "$TARGETARCH" in arm64) a=arm64;; amd64) a=x64;; *) echo "no agent-browser is pinned for $TARGETARCH"; exit 1;; esac \
 && curl --retry 8 --retry-connrefused --connect-timeout 30 -fsSL -o /tmp/ab.tgz "https://registry.npmjs.org/agent-browser/-/agent-browser-${AGENT_BROWSER_VERSION}.tgz" \
 && echo "${AGENT_BROWSER_SHA256}  /tmp/ab.tgz" | sha256sum -c - \
 && mkdir -p /opt/agent-browser && tar -xzf /tmp/ab.tgz -C /opt/agent-browser --strip-components=1 --no-same-owner --exclude='package/bin/*' \
 && tar -xzf /tmp/ab.tgz -C /opt/agent-browser --strip-components=1 --no-same-owner "package/bin/agent-browser-linux-$a" \
 && chmod -R a+rX /opt/agent-browser && chmod 0755 "/opt/agent-browser/bin/agent-browser-linux-$a" \
 && ln -s "/opt/agent-browser/bin/agent-browser-linux-$a" /usr/local/bin/agent-browser && rm -f /tmp/ab.tgz \
 && agent-browser --version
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
