# Build context is the repository root:
#   docker build -f server/Dockerfile -t private-call .
FROM node:22-slim AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY web/ ./
RUN npm run build

FROM rust:1-slim AS server
WORKDIR /src
COPY server/Cargo.toml server/Cargo.lock ./
COPY server/src ./src
RUN cargo build --release --locked

FROM debian:bookworm-slim
RUN useradd --system --no-create-home private-call
COPY --from=server /src/target/release/private-call-server /usr/local/bin/private-call-server
COPY --from=web /web/dist /app/web
ENV LISTEN=0.0.0.0:8080 STATIC_DIR=/app/web
USER private-call
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/private-call-server"]
