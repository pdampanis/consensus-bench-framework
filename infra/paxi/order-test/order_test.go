package epaxos

// Question: do all replicas execute two conflicting committed writes of two
// command leaders in the same order? The published protocol guarantees it
// (Moraru et al. 2013, Sec. 4.2, "execution consistency"). Paxi does not.
//
// Three real Replica objects run the whole protocol of commit 6823d0b. Only
// the network is replaced: one FIFO queue per ordered pair of nodes, as one TCP
// connection gives, and the test picks which queue delivers next. No message is
// lost, and no code of the package is changed.

import (
	"flag"
	"fmt"
	"math/rand"
	"os"
	"path/filepath"
	"reflect"
	"testing"

	"github.com/ailidani/paxi"
)

const A, B, C = paxi.ID("1.1"), paxi.ID("1.2"), paxi.ID("1.3")

var ids = []paxi.ID{A, B, C}

const x = paxi.Key(100)

func TestMain(m *testing.M) {
	flag.Parse()
	dir, err := os.MkdirTemp("", "paxi")
	if err != nil {
		panic(err)
	}
	cfg := filepath.Join(dir, "config.json")
	os.WriteFile(cfg, []byte(`{"address":{"1.1":"chan://a:1","1.2":"chan://b:2","1.3":"chan://c:3"}}`), 0o644)
	flag.Set("config", cfg)
	flag.Set("log_dir", dir)
	paxi.Simulation()
	paxi.Init()
	os.Exit(m.Run())
}

type link struct{ from, to paxi.ID }

type network struct {
	queue map[link][]interface{}
	r     map[paxi.ID]*Replica
	order map[paxi.ID][]string // values of x in the order of execution
}

// node is the real paxi.Node (with its real key-value store); only sending is
// replaced, and Execute also writes down the order.
type node struct {
	paxi.Node
	id  paxi.ID
	net *network
}

func (n *node) Send(to paxi.ID, m interface{}) {
	l := link{n.id, to}
	n.net.queue[l] = append(n.net.queue[l], m)
}

func (n *node) Broadcast(m interface{}) {
	for _, to := range ids {
		if to != n.id {
			n.Send(to, m)
		}
	}
}

func (n *node) Execute(c paxi.Command) paxi.Value {
	if c.Key == x {
		n.net.order[n.id] = append(n.net.order[n.id], string(c.Value))
	}
	return n.Node.Execute(c)
}

func newNetwork() *network {
	n := &network{map[link][]interface{}{}, map[paxi.ID]*Replica{}, map[paxi.ID][]string{}}
	for _, id := range ids {
		r := NewReplica(id)
		r.Node = &node{Node: r.Node, id: id, net: n}
		n.r[id] = r
	}
	// One write of each node to a key of its own, so that the writes under test
	// are in slot 1 (attributes() cannot record a dependency on slot 0).
	for i, id := range ids {
		n.write(id, paxi.Key(i+1), "warm-up", i)
	}
	n.drain()
	return n
}

// write gives a client request to a command leader. The reply to the client is
// left out: its channel is private to package paxi.
func (n *network) write(leader paxi.ID, k paxi.Key, v string, cid int) {
	r := n.r[leader]
	r.handleRequest(paxi.Request{Command: paxi.Command{Key: k, Value: paxi.Value(v), ClientID: leader, CommandID: cid}})
	r.log[leader][r.slot[leader]].request = nil
}

// deliver hands the oldest message of one link to its receiver.
func (n *network) deliver(from, to paxi.ID) string {
	l := link{from, to}
	m := n.queue[l][0]
	n.queue[l] = n.queue[l][1:]
	r := n.r[to]
	switch m := m.(type) {
	case PreAccept:
		r.handlePreAccept(m)
	case PreAcceptReply:
		r.handlePreAcceptReply(m)
	case Accept:
		r.handleAccept(m)
	case AcceptReply:
		r.handleAcceptReply(m)
	case Commit:
		r.handleCommit(m)
	default:
		panic(fmt.Sprintf("unknown message %T", m))
	}
	return reflect.TypeOf(m).Name()
}

func (n *network) waiting() (ls []link) {
	for _, f := range ids {
		for _, t := range ids {
			if len(n.queue[link{f, t}]) > 0 {
				ls = append(ls, link{f, t})
			}
		}
	}
	return ls
}

func (n *network) drain() {
	for ls := n.waiting(); len(ls) > 0; ls = n.waiting() {
		n.deliver(ls[0].from, ls[0].to)
	}
}

func (n *network) value(id paxi.ID) string { return string(n.r[id].Get(x)) }

func (n *network) sameValue() bool {
	return n.value(A) == n.value(B) && n.value(B) == n.value(C)
}

// checkCommitted: every replica holds both writes, committed, with the same
// command, sequence number and dependencies. So the protocol phase agreed, and
// any difference comes from the execution.
func (n *network) checkCommitted(t *testing.T) {
	t.Helper()
	for _, l := range []paxi.ID{A, C} {
		want := n.r[l].log[l][1]
		for _, id := range ids {
			got := n.r[id].log[l][1]
			if got == nil || got.status != COMMITTED || !got.cmd.Equal(want.cmd) || got.seq != want.seq || !reflect.DeepEqual(got.dep, want.dep) {
				t.Fatalf("instance %s.1 differs on %s: %+v, want %+v", l, id, got, want)
			}
		}
	}
}

// One schedule, step by step. The test passes when it shows what Chapter 3 of
// the thesis says: the same committed instances, but two orders of execution
// and two final values.
func TestTwoLeadersOneKey(t *testing.T) {
	n := newNetwork()
	n.write(A, x, "5", 10)
	n.write(C, x, "7", 11)
	step := func(from, to paxi.ID, want string) {
		t.Helper()
		if got := n.deliver(from, to); got != want {
			t.Fatalf("%s to %s: %s, want %s", from, to, got, want)
		}
	}
	step(A, B, "PreAccept")
	step(B, A, "PreAcceptReply") // A.1 commits on the fast path
	step(C, B, "PreAccept")
	step(B, C, "PreAcceptReply") // B reports A.1, so C.1 takes the slow path
	step(C, B, "Accept")
	step(B, C, "AcceptReply") // C.1 commits
	step(C, B, "Commit")      // B learns C.1 first
	step(A, B, "Commit")      // and A.1 second
	n.drain()
	n.checkCommitted(t)

	a, c := n.r[B].log[A][1], n.r[B].log[C][1]
	t.Logf("committed on every replica: A.1 x=%s seq=%d dep=%v; C.1 x=%s seq=%d dep=%v", a.cmd.Value, a.seq, a.dep, c.cmd.Value, c.seq, c.dep)
	for _, id := range ids {
		t.Logf("replica %s executed x=%v, final value x=%s", id, n.order[id], n.value(id))
	}
	if c.dep[A] != 1 {
		t.Fatalf("C.1 does not depend on A.1, the schedule is wrong")
	}
	want := map[paxi.ID][]string{A: {"5", "7"}, B: {"7", "5"}, C: {"7", "5"}}
	if !reflect.DeepEqual(n.order, want) || n.value(A) != "7" || n.value(B) != "5" || n.value(C) != "5" {
		t.Errorf("executed %v, want %v", n.order, want)
	}
}

// Control: the second write starts after the first has reached every replica.
func TestControlOneAfterTheOther(t *testing.T) {
	n := newNetwork()
	n.write(A, x, "5", 10)
	n.drain()
	n.write(C, x, "7", 11)
	n.drain()
	n.checkCommitted(t)
	for _, id := range ids {
		t.Logf("replica %s executed x=%v, final value x=%s", id, n.order[id], n.value(id))
	}
	if !n.sameValue() || n.value(A) != "7" {
		t.Error("the replicas differ although the writes do not overlap")
	}
}

// Random delivery orders of the same two writes.
func TestRandomDelivery(t *testing.T) {
	const runs = 1000
	rnd := rand.New(rand.NewSource(1))
	differ := 0
	for i := 0; i < runs; i++ {
		n := newNetwork()
		n.write(A, x, "5", 10)
		n.write(C, x, "7", 11)
		for ls := n.waiting(); len(ls) > 0; ls = n.waiting() {
			l := ls[rnd.Intn(len(ls))]
			n.deliver(l.from, l.to)
		}
		n.checkCommitted(t)
		if !n.sameValue() {
			differ++
		}
	}
	t.Logf("%d of %d random delivery orders end with different values", differ, runs)
	if differ == 0 {
		t.Error("no delivery order gives different values")
	}
}
