# nido-runtime: the toolchain every container of nido's runtime runs on — the core, intake, the
# dashboard, every Job — the same on every machine and architecture (TARGETARCH: amd64, arm64).
# Built by `bb nido:runtime:image:build`; the release image (release.Dockerfile) adds nido's
# source to it. Bump the pins together and rebuild on every machine.
# Each external base is pinned by the digest of its multi-arch index (`docker buildx imagetools
# inspect <name:tag>`): the build pulls it by that digest and checks it got exactly these
# (tasks.nido-container/build-base!), so no tag a CI build moves on the runtime's daemon is ever
# built on. Bump a tag and its digest together.
# the runtime's CLI and its plugins, pinned to one release
FROM docker:29.10.2-cli@sha256:cc8dfc3346c62e18fef4a763004e6a4a09edbe23c2796b5a531bc416fea27439 AS docker-cli
# nido-keep, the one program that reads or writes a clutch's credentials (keep/keep.c), tried as
# keep/test.sh says and then linked statically: it runs with the setuid bit of the credentials' user,
# and takes nothing from its environment, no library either
FROM gcc:15-bookworm@sha256:9ca91b05c7b07d2979f16413e8b2cd6ec8a7c80ffca4121ccab0aeba33f90460 AS keep
COPY keep /keep
RUN sh /keep/test.sh \
 && gcc -std=c11 -O2 -Wall -Wextra -Werror -fstack-protector-strong -D_FORTIFY_SOURCE=2 -static -o /nido-keep /keep/keep.c \
 && ! readelf -d /nido-keep | grep -q NEEDED
FROM eclipse-temurin:21-jdk-noble@sha256:a14f6874e06bff96fbb3eba067a30fdb3581cf6ec59e1666b0e32b8635242138
# Every file fetched below is of a pinned version and checked against its SHA-256 for each architecture
# before it is run or unpacked; bump a version and its sums together. npm's packages are checked against
# npm-package-lock.json, a git checkout is of the commit named, and Ubuntu's packages come signed from
# its archive.
ARG BB_VERSION=1.13.229
ARG BB_SHA256_arm64=d85a95210efe6d8fd3b534f3d594948e3f30fa1c5864044773105ad3e2d79096
ARG BB_SHA256_amd64=64fb984991c6e68f44e8a9391176a9bb411f9b9ae9959a6bca5307c75a7414da
# the installer, which checks the tarball it fetches against the sum it names itself
ARG CLOJURE_VERSION=1.12.6.1673
ARG CLOJURE_INSTALLER_SHA256=5ae63b082ed33bf4c29bf1a8317c5c15249d1bc753676b2f5177fb3804ad6f77
ARG JJ_VERSION=0.47.1
ARG JJ_SHA256_arm64=0f300e1576de8dabe0a9dedf0b87ae44f8accea5cf54d9a342a51061c1fb1bcd
ARG JJ_SHA256_amd64=d4b657f622ee50929c8916466dfa3d6a6c17a0a32b50e7b2c793707ec9ebcad7
ARG NODE_VERSION=22.24.0
ARG NODE_SHA256_arm64=2c80687029b236cb3db838be270e061391b6cee0bf32ac9aa303a3f15c405152
ARG NODE_SHA256_amd64=d97f6cf3dcda8aac8401ffc168b0e6b6debb387a10816752e40e4bc88de33fa2
ARG GH_VERSION=2.103.3
ARG GH_SHA256_arm64=ee32df2323c8847f5fac6cb6b4b69ca75828e9329a8f22f677021f7b3306ce63
ARG GH_SHA256_amd64=4c806978ffce1cec70853302a56d70ac6da4f19bae7adca4e1a8ab00633dd91d
ARG NOTION_CLI_VERSION=0.7.0
ARG NOTION_CLI_SHA256_arm64=d6663b643c3df499be285235195c06bc52966dc31c601e753eca9a77a8466b28
ARG NOTION_CLI_SHA256_amd64=2233f6f6e2852d146f9a13b984a1582a1c786aa64e5f6c63db8abaeb4ef97ea1
# clj-nrepl-eval, what a briefing has an agent evaluate at a session's REPL with: its source commit,
# and the one library it loads
ARG CLJ_NREPL_EVAL_COMMIT=a69a2864c484ce226930538b5c33dfbbd8b065c9
ARG PARINFERISH_VERSION=0.8.0
ARG PARINFERISH_SHA256=bcc130a6fd244609cbf28573c328d4c673b7720d35b0c09824d64508e9fa3c0e
# fukan's query engine (the cozo_java its deps.edn names): its native library, by architecture
ARG COZO_VERSION=0.7.5
ARG COZO_SHA256_arm64=49d31e5efe454275654f69e34ee46965f983779cbc436eef0ca11f054b5b520f
ARG COZO_SHA256_amd64=1632b9f7d96c4ace8d47bfb0178c3ca59148ff55cbc30651c2de47a25b7e349a
# git from the git-core PPA, pinned: the PPA itself drops a version within about a day of a newer one, so
# it is taken from Launchpad's snapshot of the PPA at one moment, which goes on holding what the PPA held
# then (its snapshots of this PPA begin on 2026-11-12). Bump GIT_VERSION and GIT_SNAPSHOT together: a
# moment at which `apt-cache policy git` names that version. The snapshot's Release file names no
# Valid-Until, so apt does not refuse it for its age; were one to, check-valid-until=no on its source line
# would meet that, the signature checked all the same.
ARG GIT_VERSION=1:2.56.1-0ppa1~ubuntu24.04.1
ARG GIT_SNAPSHOT=20261229T000000Z
ARG TARGETARCH
# A package server that answers 503, or not at all, for a few minutes does not end the build: apt asks
# for each file ten times more, the waits doubling to 30 s, about three minutes in all (it gives up after
# seven seconds by itself), here and in every image built on this one. An index that still could not be
# fetched ends the build there (Error-Mode): apt would go on without it, and then say that the version
# asked for does not exist.
RUN printf 'Acquire::Retries "10";\n' > /etc/apt/apt.conf.d/80-nido-retries
# the key the PPA is signed with, F911 AB18 4317 630C 5997  0973 E363 C90F 8F1B 6217, trusted for that
# source alone: taken from Launchpad (the PPA's getSigningKeyData), its fingerprint compared with
# keyserver.ubuntu.com's and with the one the devcontainers git feature names on GitHub
COPY git-core-ppa.asc /etc/apt/keyrings/git-core-ppa.asc
RUN apt-get -o APT::Update::Error-Mode=any update && apt-get install -y --no-install-recommends \
      curl ca-certificates python3 perl procps ripgrep jq rlwrap zsh openssh-client xz-utils tini rsync \
      postgresql-client sqlite3 libnss-wrapper tzdata tzdata-legacy \
 && echo "deb [signed-by=/etc/apt/keyrings/git-core-ppa.asc] https://snapshot.ppa.launchpadcontent.net/git-core/ppa/ubuntu/${GIT_SNAPSHOT} noble main" \
      > /etc/apt/sources.list.d/git-core-ppa.list \
 && apt-get -o APT::Update::Error-Mode=any update \
 && apt-get install -y --no-install-recommends git=${GIT_VERSION} \
 && rm -rf /var/lib/apt/lists/*
# a clutch runs in its host's zone, given as TZ (nido.platform.runtime/settled-zone). Without the zones'
# files git, jj and date read any TZ as UTC and say nothing: a winter and a summer date prove them here.
# tzdata-legacy holds the older names (US/Pacific, Asia/Calcutta) a host may still go by.
RUN test "$(TZ=Europe/Paris date -d '2026-01-15 12:00 UTC' '+%H %Z')" = '13 CET' \
 && test "$(TZ=Europe/Paris date -d '2026-07-15 12:00 UTC' '+%H %Z')" = '14 CEST' \
 && test -f /usr/share/zoneinfo/US/Pacific
# every download retried: each build of this image fetches every piece afresh (--no-cache: BuildKit's
# cache is shared with CI's builds, tasks.nido-container/build-base!), so one dropped transfer would
# otherwise refuse an upgrade. curl's --retry retries a transient failure — a timeout, an HTTP 408, 429
# or 5xx, and with retry-connrefused a refused connection — and restarts the transfer from its start,
# eight times, the waits doubling from 1 s: about four minutes in all. Every download,
# installer scripts included, goes to a file and runs only once the file is whole: an installer
# piped straight into a shell would run a prefix a dropped transfer cut off.
# What is nido's own and more than one file lies under /opt/nido/tools, and /usr/local is left to a
# project: its session image unpacks a node, an npm or a Clojure of its own there, and files of two
# versions in one directory are a tool that fails without a word. /opt/nido/bin comes last on PATH,
# so a project's own node is the one its commands find; nido's npm programs name nido's by its path.
ENV PATH=$PATH:/opt/nido/bin:/opt/nido/tools/node/bin
RUN mkdir -p /opt/nido/bin /opt/nido/tools/node
RUN printf 'retry = 8\nretry-connrefused\nconnect-timeout = 30\n' > /root/.curlrc
RUN case "$TARGETARCH" in arm64) a=arm64; s=${NODE_SHA256_arm64};; *) a=x64; s=${NODE_SHA256_amd64};; esac \
 && curl -fsSL -o /tmp/node.txz https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-$a.tar.xz \
 && echo "$s  /tmp/node.txz" | sha256sum -c - \
 && tar xJf /tmp/node.txz -C /opt/nido/tools/node --strip-components=1 --no-same-owner --exclude='*.md' --exclude='*/LICENSE' && rm -f /tmp/node.txz
RUN case "$TARGETARCH" in arm64) a=aarch64; s=${BB_SHA256_arm64};; *) a=amd64; s=${BB_SHA256_amd64};; esac \
 && curl -fsSL -o /tmp/bb.tgz https://github.com/babashka/babashka/releases/download/v${BB_VERSION}/babashka-${BB_VERSION}-linux-$a-static.tar.gz \
 && echo "$s  /tmp/bb.tgz" | sha256sum -c - && tar xzf /tmp/bb.tgz -C /usr/local/bin --no-same-owner bb && rm -f /tmp/bb.tgz
RUN curl -fsSL -o /tmp/clojure-install.sh https://download.clojure.org/install/linux-install-${CLOJURE_VERSION}.sh \
 && echo "${CLOJURE_INSTALLER_SHA256}  /tmp/clojure-install.sh" | sha256sum -c - \
 && bash /tmp/clojure-install.sh --prefix /opt/nido/tools/clojure && rm -f /tmp/clojure-install.sh \
 && ln -s /opt/nido/tools/clojure/bin/clojure /opt/nido/tools/clojure/bin/clj /opt/nido/bin/ && clojure --version
RUN case "$TARGETARCH" in arm64) a=aarch64; s=${JJ_SHA256_arm64};; *) a=x86_64; s=${JJ_SHA256_amd64};; esac \
 && curl -fsSL -o /tmp/jj.tgz https://github.com/jj-vcs/jj/releases/download/v${JJ_VERSION}/jj-v${JJ_VERSION}-$a-unknown-linux-musl.tar.gz \
 && echo "$s  /tmp/jj.tgz" | sha256sum -c - && tar xzf /tmp/jj.tgz -C /usr/local/bin --no-same-owner ./jj && rm -f /tmp/jj.tgz
# GitHub's CLI (landing, merge detection, PR checks) and the Notion CLI (triage), each
# authenticated by the environment the core hands a container: GH_TOKEN, NOTION_TOKEN
RUN case "$TARGETARCH" in arm64) g=${GH_SHA256_arm64}; n=${NOTION_CLI_SHA256_arm64};; *) g=${GH_SHA256_amd64}; n=${NOTION_CLI_SHA256_amd64};; esac \
 && curl -fsSL -o /tmp/gh.tgz https://github.com/cli/cli/releases/download/v${GH_VERSION}/gh_${GH_VERSION}_linux_${TARGETARCH}.tar.gz \
 && echo "$g  /tmp/gh.tgz" | sha256sum -c - && tar xzf /tmp/gh.tgz -C /tmp && mv /tmp/gh_${GH_VERSION}_linux_${TARGETARCH}/bin/gh /usr/local/bin/gh && rm -rf /tmp/gh_* /tmp/gh.tgz \
 && curl -fsSL -o /tmp/notion.tgz https://github.com/4ier/notion-cli/releases/download/v${NOTION_CLI_VERSION}/notion-cli_${NOTION_CLI_VERSION}_linux_${TARGETARCH}.tar.gz \
 && echo "$n  /tmp/notion.tgz" | sha256sum -c - && tar xzf /tmp/notion.tgz -C /usr/local/bin notion && rm -f /tmp/notion.tgz \
 && gh --version && notion --version
# Cozo's native library, checked. Its Java binding downloads it into ~/.cozo_java_native_lib the first
# time a JVM finds none there, straight to the name it is loaded by: a transfer cut short, or a second
# JVM starting during one, maps a part of a library, and that JVM and every later one of the container
# dies of a bus error. A HOME here is a container's own, so each would fetch it. nido-home links this one
# into it. A fukan on another version of Cozo would download its own, unchecked, so no image is built
# while the pinned fukan asks for another (tasks.nido-container/cozo-refusal).
RUN case "$TARGETARCH" in arm64) a=aarch64; s=${COZO_SHA256_arm64};; *) a=x86_64; s=${COZO_SHA256_amd64};; esac \
 && f=libcozo_java-${COZO_VERSION}-$a-unknown-linux-gnu.so && mkdir -p /opt/nido/tools/cozo \
 && curl -fsSL -o /tmp/cozo.gz https://github.com/cozodb/cozo/releases/download/v${COZO_VERSION}/$f.gz \
 && echo "$s  /tmp/cozo.gz" | sha256sum -c - && gunzip -c /tmp/cozo.gz > /opt/nido/tools/cozo/$f \
 && chmod 0755 /opt/nido/tools/cozo/$f && rm -f /tmp/cozo.gz
# the agents, the chat's ACP adapter and the sessions' postgres MCP server, each run by its own name:
# npx would ask the registry for them in every container. The agents never update themselves: the
# image is what moves them.
ENV DISABLE_AUTOUPDATER=1
COPY npm-package.json /opt/nido/tools/npm/package.json
COPY npm-package-lock.json /opt/nido/tools/npm/package-lock.json
# npm goes on without a native package whose download was cut off: claude's own install then fails, and
# npm calls one without codex's, or without the claude the chat's adapter runs, a good one. An install is
# good once all three are there; else it is made again, twice at most.
RUN cd /opt/nido/tools/npm \
 && case "$TARGETARCH" in arm64) a=arm64;; *) a=x64;; esac \
 && whole() { node_modules/.bin/claude --version && node_modules/.bin/codex --version \
      && test -x node_modules/@anthropic-ai/claude-agent-sdk-linux-$a/claude \
      || { echo "npm error: the install lacks a native package of claude, codex or claude-agent-sdk" >&2; return 1; }; } \
 && t=1 && until npm ci --no-audit --no-fund && whole; do [ $t -lt 3 ] || exit 1; t=$((t+1)); done \
 && npm cache clean --force \
 && for b in claude codex claude-agent-acp mcp-server-postgres; do \
      p=/opt/nido/tools/npm/node_modules/.bin/$b; \
      if head -1 $p | grep -aq '^#!.*node'; then p="/opt/nido/tools/node/bin/node $p"; fi; \
      printf '#!/bin/sh\nexec %s "$@"\n' "$p" > /opt/nido/bin/$b && chmod 0755 /opt/nido/bin/$b; done \
 && claude --version && codex --version
# clj-nrepl-eval from its source commit, which git checks. Its first form fetches its one library when
# it starts; here the library lies beside it, checked, and that form is taken out.
RUN git init -q /opt/nido/tools/clj-nrepl-eval && cd /opt/nido/tools/clj-nrepl-eval \
 && t=1 && until git fetch -q --depth 1 https://github.com/bhauman/clojure-mcp-light.git ${CLJ_NREPL_EVAL_COMMIT}; do [ $t -lt 6 ] || exit 1; sleep $((t*10)); t=$((t+1)); done \
 && git checkout -q FETCH_HEAD && test "$(git rev-parse HEAD)" = "${CLJ_NREPL_EVAL_COMMIT}" && rm -rf .git \
 && curl -fsSL -o parinferish.jar https://repo.clojars.org/parinferish/parinferish/${PARINFERISH_VERSION}/parinferish-${PARINFERISH_VERSION}.jar \
 && echo "${PARINFERISH_SHA256}  parinferish.jar" | sha256sum -c - \
 && sed -i '1{/^(babashka\.deps\/add-deps /d}' src/clojure_mcp_light/nrepl_eval.clj \
 && ! grep -q add-deps src/clojure_mcp_light/nrepl_eval.clj \
 && printf '#!/bin/sh\nd=/opt/nido/tools/clj-nrepl-eval\nexec bb -cp "$d/src:$d/parinferish.jar" -m clojure-mcp-light.nrepl-eval "$@"\n' > /opt/nido/bin/clj-nrepl-eval \
 && chmod 0755 /opt/nido/bin/clj-nrepl-eval && clj-nrepl-eval --help > /dev/null
# the runtime's CLI, with BuildKit (buildx) for the image builds nido runs through its gate
COPY --from=docker-cli /usr/local/bin/docker /usr/local/bin/docker
# what it hands a container by name (a Job's token to the core, a chat's key) is in its own
# environment: of a program its user may run and not read, the kernel shows that to root alone
RUN chmod 0711 /usr/local/bin/docker
COPY --from=docker-cli /usr/local/libexec/docker/cli-plugins /usr/local/libexec/docker/cli-plugins
# any uid a container is run as trusts the checkouts it did not create, and finds a HOME to make
RUN git config --system --add safe.directory '*' && mkdir -p /nido/user && chmod 1777 /nido/user
# GitHub over https, with the clutch's token: a credential helper answering with NIDO_GITHUB_TOKEN,
# which the core gives every container it starts (nido-git-credential), and every ssh spelling of a GitHub URL read as https — no container holds
# an ssh key — so a project's private git deps (`git@github.com:org/repo.git`) and `jj git fetch`
# resolve in the runtime. In the system config, which a project's GIT_CONFIG_GLOBAL leaves in force.
COPY nido-git-credential /usr/local/bin/nido-git-credential
RUN git config --system credential.https://github.com.helper /usr/local/bin/nido-git-credential \
 && git config --system --add url.https://github.com/.insteadOf git@github.com: \
 && git config --system --add url.https://github.com/.insteadOf ssh://git@github.com/
# What nido writes into a session's worktree is never committed: the hooks baseline in
# .claude/settings.local.json (nido.session.launcher), Codex's AGENTS.override.md
# (nido.session.agent-guidance) and a person's config moved aside as <path>.nido-backup or, once
# that exists, <path>.nido-backup.<n> — so the pattern is *.nido-backup* (nido.session.declared).
# On the host a person's global excludes carried this; here HOME is the container's own, so the
# system config names the file. jj honours it in a non-colocated workspace too.
# /etc/nido/gitconfig names it again for nido's own jj/git calls, which run with
# GIT_CONFIG_NOSYSTEM and that file as GIT_CONFIG_GLOBAL (nido.platform.vcs-safe).
RUN mkdir -p /etc/nido \
 && printf '**/.claude/settings.local.json\n/AGENTS.override.md\n*.nido-backup*\n' > /etc/nido/gitignore \
 && printf '[core]\n\texcludesFile = /etc/nido/gitignore\n' > /etc/nido/gitconfig \
 && git config --system core.excludesFile /etc/nido/gitignore
# Every interactive shell's setup (nido-shellrc): bare git fails loudly in a jj session worktree.
COPY nido-shellrc /etc/profile.d/nido.sh
# OpenSSH's tools for any uid a container runs as: one the image names no passwd entry for (the
# Mac's 501) gets one, for the command alone, through nss_wrapper (nido-nss) — the mothership's
# intake fetches a remote's phonehome outbox over ssh (nido.platform.phonehome).
COPY nido-nss /usr/local/bin/nido-nss
RUN for t in ssh scp sftp ssh-keygen ssh-add; do ln -s nido-nss /usr/local/bin/$t; done
# Commits are signed over ssh by the clutch's signer: nido-signer is what its container runs, nido-sign
# what git and jj sign with everywhere else, and jj-signing.toml jj's configuration there (JJ_CONFIG,
# which the runtime sets; git's comes by environment, nido.platform.vcs-guard).
COPY nido-signer nido-sign /usr/local/bin/
COPY jj-signing.toml /etc/nido/jj-signing.toml
# `nido <verb>`: nido's tasks from the cwd, as the host's `nido` shell function runs them
COPY nido /usr/local/bin/nido
RUN printf '\n. /etc/profile.d/nido.sh\n' >> /etc/bash.bashrc
# the credentials' keeper: 970 is its KEEP_UID (keep/keep.c, nido.platform.runtime/keep-uid)
COPY --from=keep /nido-keep /usr/local/bin/nido-keep
RUN chown 970:970 /usr/local/bin/nido-keep && chmod 4755 /usr/local/bin/nido-keep
# the container's own ~/.claude.json, copied from the claude volume's nido-claude.json when absent
COPY nido-home /usr/local/bin/nido-home
ENV NIDO_RUNTIME=1 HOME=/nido/user
# subreaper, so it reaps beneath the init `docker run --init` puts first
ENTRYPOINT ["/usr/bin/tini", "-s", "--", "/usr/local/bin/nido-home"]
