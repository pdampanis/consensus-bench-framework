# Runs order_test.go inside the unchanged epaxos package of the Paxi commit
# that the thesis measures. The commit and the Go image are those of ../Dockerfile.
#
#   docker build -t paxi-order-test infra/paxi/order-test
#   docker run --rm --network none paxi-order-test
FROM golang:1.21-alpine
RUN apk add --no-cache git
ARG PAXI_COMMIT=6823d0b0fb1690a906391bcd5b4e0b01486ea2bd
RUN git clone https://github.com/ailidani/paxi.git /src \
 && cd /src && git checkout -q ${PAXI_COMMIT}
COPY order_test.go /src/epaxos/
WORKDIR /src/epaxos
RUN go test -vet=off -c -o /order-test .
CMD ["/order-test", "-test.v"]
