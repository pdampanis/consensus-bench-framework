# HotStuff (asonnino/hotstuff at dc01ac8: a research implementation of the
# 2-chain HotStuff variant, per its README and the commit rule in core.rs,
# NOT the PODC'19 paper's three-phase protocol) — built from SOURCE because
# the project publishes no container image. Reproducibility pin (D2,
# adapted — the paxi pattern):
# the SOURCE COMMIT is baked in below. Upstream ships NO Cargo.lock, so the
# commit alone does not pin the dependency tree: Cargo.lock beside this file
# does (22 Dec 2026, `CARGO_RESOLVER_INCOMPATIBLE_RUST_VERSIONS=fallback cargo
# generate-lockfile` with this rustc). Without it the build broke in December
# 2026: "textwrap@0.16.4 requires rustc 1.88". Images built before that date
# (the suite's local ones) resolved their dependencies at build time.
#
#   docker build -t hotstuff:dc01ac8 infra/hotstuff
#
# Two binaries, no entrypoint (the golden invokes them explicitly):
#   node   — keys --filename F | run --keys F --committee F
#            [--parameters F] --store PATH   (-v..-vvvv sets log level;
#            the benchmark feature's log lines feed logs.py's SUMMARY,
#            which HotStuffSummary (P2.5) parses — logs ARE its metrics)
#   client — <target ADDR> --timeout INT --size INT --rate INT
#            --nodes [ADDR...]  (waits for every --nodes address to be
#            reachable before starting; the SUT's OWN load generator —
#            the documented measurement boundary for this system)
# rust >= 1.85: the locked dependency tree has zeroize_derive 1.5.0,
# whose manifest needs the edition2024 cargo feature (measured red on
# 1.82: "feature `edition2024` is required").
FROM rust:1.85-slim-bookworm AS build
# clang/libclang + g++/make: the store crate builds RocksDB from source
# (librocksdb-sys → bindgen needs libclang; cc needs a C++ toolchain) —
# measured red without them ("Unable to find libclang").
RUN apt-get update \
 && apt-get install -y --no-install-recommends git ca-certificates \
      clang libclang-dev g++ make \
 && rm -rf /var/lib/apt/lists/*
ARG HOTSTUFF_COMMIT=dc01ac8626a64342f6a76ae6f8914535dd090bdd
RUN git clone https://github.com/asonnino/hotstuff.git /src \
 && cd /src && git checkout -q ${HOTSTUFF_COMMIT}
WORKDIR /src/node
# The client binary requires the benchmark feature (Cargo.toml
# required-features); building from the node crate dir builds both bins.
COPY Cargo.lock /src/Cargo.lock
RUN cargo build --release --locked --features benchmark

FROM debian:bookworm-slim
COPY --from=build /src/target/release/node /usr/local/bin/node
COPY --from=build /src/target/release/client /usr/local/bin/client
