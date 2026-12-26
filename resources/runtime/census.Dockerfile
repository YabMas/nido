# The census's image: nido's release with a browser to drive (`bb nido:census`). Never part of the
# release image itself; the core builds it on demand FROM the release that runs
# (`nido.platform.runtime/census-image!`), through its gate, as it builds a project's session image.
# Chrome for Testing ships no linux-arm64 build, so the browser is Playwright's Chromium on both
# architectures, on PATH as `chromium`, where agent-browser looks for one.
ARG BASE
FROM ${BASE}
ARG AGENT_BROWSER_VERSION=0.45.1
ARG PLAYWRIGHT_VERSION=1.66.1
USER root
ENV PLAYWRIGHT_BROWSERS_PATH=/opt/ms-playwright
RUN npm install -g agent-browser@${AGENT_BROWSER_VERSION} playwright@${PLAYWRIGHT_VERSION} \
 && playwright install --with-deps chromium \
 && ln -s "$(ls -d /opt/ms-playwright/chromium-*/chrome-linux*/chrome | head -1)" /usr/local/bin/chromium \
 && test -x /usr/local/bin/chromium \
 && chmod -R a+rX /opt/ms-playwright \
 && npm cache clean --force && rm -rf /var/lib/apt/lists/*
