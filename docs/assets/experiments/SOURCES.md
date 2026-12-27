# The animations of the experiments, and where each statement comes from

Seven pictures, one per experiment (E5 has one per system). `../build_assets.py` writes them and
`steps.json`, which gives for each picture the length of the loop (`T`) and, for each step, the second
at which it is complete, with a caption. The pictures show how an experiment works. They hold no
measured result, and no length in them is to scale.

"ch3" to "ch5" are the chapters of the thesis in `thesis/content/en/`; the names after them are block ids.

| Picture | Statement | Source |
|---|---|---|
| e1 | 4 systems, 25, 75, 100 % of each one's own r_max, 8 runs per cell, 96 runs; 75 % is the main comparison | ch5 `method.exp.tab`, `method.exp.list`; `campaign/matrix.yaml` |
| e1 | One client for all systems; planned times are fixed before the run | ch5 `method.harness.01`, `method.openloop.02` |
| e1 | Keys from a fixed set of 1,000, in the same order for the systems that share block, run number and conflict ratio | ch5 `method.workload.01` |
| e1 | Where a write enters: etcd, EPaxos and CometBFT all nodes in turn, Paxos node 1 | ch5 `method.commit.tab`; `EtcdDriver`, `PaxiDriver`, `CometBftDriver` |
| e1 | Fresh cluster for every run; 60 s warm-up, then at least 120 s; latency from the planned time | ch5 `method.testbed.fresh`, `method.exp.length`, `method.openloop.02` |
| e2 | Baseline is the E1 cell of etcd at 75 %; E2a adds `--unsafe-no-fsync`; E2b sends every write to the leader | ch5 `method.exp.tab`, `method.testbed.config`; ch3 `cft.raft.impl.06` |
| e2 | Two of three writes reach a follower first, which forwards them | ch3 `cft.raft.impl.04` |
| e2 | Each member flushes before it confirms; a majority commits; the member that received the write answers after it applied it | ch3 `cft.raft.impl.01`; ch5 `method.commit.tab`; ch2 `background.lmin.terms` |
| e2 | Without the flush the data is in the page cache | ch3 `cft.raft.impl.06` |
| e3 | etcd with 3, 5, 7 nodes, CometBFT with 4 and 7, each at 100 % of the r_max of its size; the smallest sizes come from E1 | ch5 `method.exp.tab`, `method.exp.list` |
| e3 | n = 2f + 1 with majority f + 1; n = 3f + 1 with 2f + 1 votes (3 of 4, 5 of 7) | ch2 `background.quorums.cft`, `background.quorums.bft`; ch4 `bft.tm.alg.01`, `bft.tm.pred.01` |
| e3 | Copies per write: n - 1. Votes per block: 2 rounds, each of n votes to the n - 1 others (12 and 42). Counted from the protocol; CometBFT spreads the votes by gossip, so the packets on the wire can differ | ch3 `cft.raft.pred.01`; ch4 `bft.tm.alg.01`, `bft.tm.alg.05`, `bft.scale.rq5` |
| e4 | One shared rate, 75 % of the smaller r_max; 0 and 50 % of the writes on one key; 20 runs per cell | ch5 `method.exp.tab`, `method.workload.02` |
| e4 | Paxos: the leader needs one round trip to a majority | ch3 `cft.paxos.alg.multi`, `cft.paxos.impl.02` |
| e4 | EPaxos at n = 3: PreAccept to every replica, one equal answer is enough, else the accept phase on a majority | ch3 `cft.epaxos.impl.fast`, `cft.epaxos.alg.02`; Paxi at commit 6823d0b, `epaxos/replica.go` |
| e4 | Only some writes need the second round trip: at 50 %, two concurrent writes meet on one key with a probability of about one quarter | ch5 `method.workload.02` |
| e5 | Warm-up 60 s, kill at 120 s, end at 240 s; `docker kill` over SSH | ch5 `method.exp.length`, `method.exp.fault` |
| e5-etcd | The leader is found at the moment of the kill; 50 % of r_max, 30 trials | ch5 `method.exp.fault`, `method.exp.tab` |
| e5-etcd | A follower that hears no leader asks for votes and needs a majority | ch3 `cft.raft.alg.01`, `cft.raft.alg.example` |
| e5-etcd | Failover time: from the kill mark to the first commit. Longest gap: full seconds without a commit | ch5 `method.exp.failover` |
| e5-cometbft | One validator, rotating over the four from trial to trial; the proposer changes at every height | ch5 `method.exp.fault`; ch4 `bft.tm.alg.05` |
| e5-cometbft | Prevote and precommit, 3 of 4 each | ch4 `bft.tm.alg.01` |
| e5-cometbft | The turn of the stopped validator: `timeout_propose`, nil votes, `timeout_precommit`, then the next proposer; again every four heights | ch4 `bft.tm.pred.01`, `bft.tm.alg.02`, `bft.tm.impl.03` |
| e5-cometbft | Every gap is reported | ch5 `method.stats.failover` |
| e5-paxos | 12.5 % of r_max, 3 trials; the client enters at node 2, node 1 is the leader | ch5 `method.exp.tab`, `method.exp.fault`; `RemoteRunner.driverEndpoints` |
| e5-paxos | Committed when a majority has it in memory; node 2 passes the answer on | ch3 `cft.paxos.impl.02`; `PaxiDriver` |
| e5-paxos | Node 2 goes on forwarding, no failure detector, no election; the client gives up after 5 s | ch3 `cft.paxos.impl.03`; ch5 `method.outcomes.01` |
| e5-paxos | No commit until the end is the expected observation, a property of Paxi | ch5 `method.exp.fault`; ch3 `cft.paxos.impl.04`, `cft.paxos.pred.01` |

What the pictures leave out: in e2 the leader of etcd also flushes while it sends the copies; in e4 the
commit messages after the answer; in e5-cometbft the writes that the client sends to the stopped
validator, which fail; in e5-etcd that some writes after the kill are refused and others time out.
