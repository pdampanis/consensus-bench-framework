# Do the replicas of Paxi's EPaxos execute conflicting writes in the same order?

No. Chapter 3 of the thesis says that two replicas can execute two conflicting
writes in different orders and end with different values. This test shows it on
the Paxi commit that the thesis measures (`6823d0b`), with no change to its code.

## Run it
From the root of the repository. It needs Docker, and the build needs the internet.
```bash
docker build -t paxi-order-test infra/paxi/order-test
docker run --rm --network none paxi-order-test
```

## What it does
Three real `Replica` objects of Paxi run the whole protocol. Only the network is
replaced: a queue for each pair of nodes, and the test picks the message that
arrives next. No message is lost.

| Test | Result |
|---|---|
| `TestTwoLeadersOneKey`: two nodes lead a write to the same key at the same time | All three replicas commit the same two writes with the same dependencies. They execute them as 5, 7 on the first and 7, 5 on the other two. The final values are 7, 5 and 5 |
| `TestControlOneAfterTheOther`: the second write starts after the first one ended | All three replicas end with 7 |
| `TestRandomDelivery`: the first case with 1000 random orders of delivery (seed 1) | 473 of 1000 end with different values |

## Why it happens
Paxi records the dependencies of a write but does not wait for them. It executes
the writes of each command leader in slot order. The published protocol waits
for the dependencies, so every replica executes conflicting writes in the same
order (Moraru et al. 2013, Section 4.2).

## What it does not show
- How often this happened in experiment E4. This was not measured, and 473 of
  1000 is a property of the random orders in this test, not of a real network.
- Anything about the reply to the client, which the test leaves out.
