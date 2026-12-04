ARG BUILD_BASE=europe-north1-docker.pkg.dev/cgr-nav/pull-through/nav.no/node:24-dev
ARG RUNTIME_BASE=europe-north1-docker.pkg.dev/cgr-nav/pull-through/nav.no/node:24

FROM ${BUILD_BASE} AS build
WORKDIR /app
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ .
RUN npm run build

FROM ${RUNTIME_BASE} AS runtime
WORKDIR /app
ENV NODE_ENV=production \
    NEXT_TELEMETRY_DISABLED=1 \
    PORT=3000 \
    HOSTNAME=0.0.0.0
COPY --from=build --chown=nonroot:nonroot /app/.next/standalone ./
COPY --from=build --chown=nonroot:nonroot /app/.next/static ./.next/static
COPY --from=build --chown=nonroot:nonroot /app/public ./public
USER nonroot
EXPOSE 3000
CMD ["server.js"]
