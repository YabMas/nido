# A nido release: the runtime image (Dockerfile) with nido's source at one commit, its Clojure and
# babashka dependencies fetched into the image, so a container of it starts offline. Tagged
# nido:<commit> by `bb nido:runtime:image:build`, from the checkout as its context, by the daemon's
# classic builder FROM the runtime image's content id (BASE=sha256:<id>) — never a tag, which a CI
# build can move. There is no default: a build that names no BASE fails. The context's
# .dockerignore (the checkout's root) is what the classic builder leaves out.
ARG BASE
FROM ${BASE}
ARG COMMIT=unknown
# the release tag (release/<yyyy-mm-dd>-<n>) naming COMMIT, where one does; none by default
ARG RELEASE_TAG=
# nido's own dependency caches live in the image, apart from any HOME: every container of a
# release finds them whatever HOME it runs with; world-writable, so any uid adds to them
ENV CLJ_CONFIG=/opt/nido/clojure GITLIBS=/opt/nido/gitlibs DEPS_CLJ_TOOLS_DIR=/opt/nido/deps.clj \
    NIDO_RELEASE=${COMMIT}
COPY . /opt/nido/src
WORKDIR /opt/nido/src
# Every jar a release's own processes load is fetched here, into /opt/nido/m2: the Clojure CLI's
# (CLJ_CONFIG's :mvn/local-repo) and bb's, whose bb.edn this image's copy alone names the same
# local repository (bb reads no CLJ_CONFIG; without it, it fetches into $HOME/.m2, which in the
# runtime is the cache volume every Job and session writes). So the core, intake, the dashboard,
# the cli, the gates and every container nido starts from the release run code from the image
# alone; a write into /opt/nido/m2 stays in that container's own layer, seen by no other. A bb.edn
# of a checkout on the code volume — a Job's, a session's — still resolves from $HOME/.m2. A release
# built from a release's own copy (/opt/nido/src) names it already, and is left as it is.
# Every session and Job runs the Clojure CLI under /opt/nido/work-clojure instead (CLJ_CONFIG and
# GITLIBS by env, nido.session.container / nido.platform.enclosure.container): the same aliases, its
# jars and git libs on the clutch's cache volume, shared by every session and Job and kept across
# their containers — a project's dependencies fetched once, not into each container's layer.
# The :fukan alias every design reading runs through: the pin, on the clutch's code volume
# (CLAUDE.md, "Which fukan answers — the pin"). Its own dependencies are fetched on first use.
RUN mkdir -p /opt/nido/clojure /opt/nido/m2 /opt/nido/gitlibs /opt/nido/deps.clj \
 && printf '{:mvn/local-repo "/opt/nido/m2"\n :aliases {:fukan {:extra-deps {fukan/fukan {:local/root "/nido/code/fukan-pin"}}\n                    :extra-paths ["."]\n                    :jvm-opts ["-Dclj-reload.auto-init=false" "-Xmx2g"]}}}\n' > /opt/nido/clojure/deps.edn \
 && { grep -q '^{:mvn/local-repo "/opt/nido/m2"$' bb.edn \
      || sed -i '0,/^{/s//{:mvn\/local-repo "\/opt\/nido\/m2"\n /' bb.edn; } \
 && grep -q '^{:mvn/local-repo "/opt/nido/m2"$' bb.edn \
 && mkdir -p /opt/nido/work-clojure \
 && sed 's|"/opt/nido/m2"|"/nido/cache/m2/repository"|' /opt/nido/clojure/deps.edn > /opt/nido/work-clojure/deps.edn \
 && clojure -P \
 && bb --config bb.edn -e nil \
 && chmod -R a+rwX /opt/nido/src /opt/nido/clojure /opt/nido/m2 /opt/nido/gitlibs /opt/nido/deps.clj /opt/nido/work-clojure
# What the release carries beside its code, recorded in its own copy of the source
# (`nido.core.release/record-release-facts!`): every namespace's code key and RELEASE_TAG; and what of it
# the dashboard shares with the core (`tasks.nido-container/record-outside-dashboard!`). A release whose
# declared readings reach I/O or an unfollowed resolve is refused here, and no image is built.
RUN bb --config bb.edn -e '(require (quote nido.core.release)) (nido.core.release/record-release-facts! "/opt/nido/src" (System/getenv "RELEASE_TAG"))' \
 && bb --config bb.edn -e '(require (quote tasks.nido-container)) (tasks.nido-container/record-outside-dashboard! "/opt/nido/src")' \
 && chmod a+r /opt/nido/src/code-keys.edn /opt/nido/src/outside-dashboard.edn
