# Oracle clients for gate G3 (plan 1.10): the upstream benchmark tools that
# the harness is compared with, at the versions the measured systems run.
#   benchmark    etcd v3.4.30 tools/benchmark (the SUT is etcd v3.4.30)
#   paxi-client  Paxi's client benchmark, commit 6823d0b (= paxi:6823d0b)
#
#   docker build -t oracles infra/oracles
#   docker run --rm oracles benchmark --help
#   docker run --rm oracles paxi-client -h
# Shipped to the loadgen by scripts/ship_images.sh.
FROM golang:1.21-alpine AS build
RUN apk add --no-cache git
ENV CGO_ENABLED=0
ARG ETCD_TAG=v3.4.30
ARG ETCD_COMMIT=ff2304879e1bf1cf6c7c5669bc08f8e32296582e
RUN git clone -q --depth 1 --branch ${ETCD_TAG} https://github.com/etcd-io/etcd.git /etcd \
 && test "$(git -C /etcd rev-parse HEAD)" = "${ETCD_COMMIT}" \
 && cd /etcd && go build -o /out/benchmark ./tools/benchmark
ARG PAXI_COMMIT=6823d0b0fb1690a906391bcd5b4e0b01486ea2bd
RUN git clone -q https://github.com/ailidani/paxi.git /paxi \
 && cd /paxi && git checkout -q ${PAXI_COMMIT} \
 && go build -o /out/paxi-client ./client

FROM alpine:3.20
COPY --from=build /out/ /usr/local/bin/
