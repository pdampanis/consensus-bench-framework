#!/usr/bin/env python3
"""Writes the pictures of README.md into docs/assets/, and one animation per
experiment, with steps.json, into docs/assets/experiments/.

Every moving part uses one clock per picture (T seconds), so a frame at time t
is the same file with animation-delay = -t. No script, font or file is used
from outside the SVG. Without animation each picture is a complete still.
steps.json gives, for each experiment, T and the seconds at which a step is
complete. The source of each statement: experiments/SOURCES.md.
Usage: build_assets.py <output folder>
"""
import json
import sys
from contextlib import contextmanager
from math import cos, hypot, pi, sin
from pathlib import Path

INK, GREY, LINE, PALE = "#1f2328", "#59636e", "#afb8c1", "#f6f8fa"
BLUE, RED, GREEN, ORANGE = "#0072B2", "#C62828", "#00805C", "#D55E00"


class Pic:
    name = "a"                                           # of the animations: a1, a2, ...

    def __init__(self, w, h, T, title, desc):
        self.w, self.h, self.T, self.title, self.desc = w, h, T, title, desc
        self.body, self.css, self.n = [], [], 0

    def add(self, s):
        self.body.append(s)

    def anim(self, frames, linear=True):
        """frames: [(t, 'css; declarations')] -> attribute that plays them."""
        self.n += 1
        name = f"{self.name}{self.n}"
        steps = "".join(f"{t / self.T * 100:.2f}%{{{d}}}" for t, d in frames)
        self.css.append(f"@keyframes {name}{{{steps}}}"
                        f".{name}{{animation:{name} {self.T}s "
                        f"{'linear' if linear else 'ease-in-out'} infinite}}")
        return f'class="{name}"'

    def between(self, spans, on="opacity:1", off="opacity:0"):
        """on during the (start, end) spans, off elsewhere; 0.2 s fades."""
        f = [(0, on if spans[0][0] <= 0 else off)]
        for a, b in spans:
            if a > 0:
                f += [(a, off), (a + .2, on)]
            if b < self.T:
                f += [(b, on), (b + .2, off)]
        f.append((self.T, on if spans[-1][1] >= self.T else off))
        return self.anim(f)

    def dot(self, pts, color=BLUE, r=6):
        """A message: pts = [(t, x, y)]. Not visible in the still picture."""
        p = lambda x, y, o: f"transform:translate({x}px,{y}px);opacity:{o}"
        t0, x0, y0 = pts[0]
        t1, x1, y1 = pts[-1]
        f = [(0, p(x0, y0, 0))]
        if t0 > 0:
            f.append((t0 - .01, p(x0, y0, 0)))
        f += [(t, p(x, y, 1)) for t, x, y in pts]
        f += [(t1 + .15, p(x1, y1, 0)), (self.T, p(x1, y1, 0))]
        self.add(f'<circle r="{r}" fill="{color}" opacity="0" {self.anim(f)}/>')

    def text(self, x, y, s, size=13, fill=INK, bold=False, anchor="start", extra=""):
        b = ' font-weight="700"' if bold else ""
        a = f' text-anchor="{anchor}"' if anchor != "start" else ""
        self.add(f'<text x="{x}" y="{y}" font-size="{size}" fill="{fill}"{b}{a} {extra}>{s}</text>')

    def rect(self, x, y, w, h, fill="#fff", stroke=LINE, rx=6, sw=1.2, extra=""):
        self.add(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{rx}" fill="{fill}" '
                 f'stroke="{stroke}" stroke-width="{sw}" {extra}/>')

    def line(self, x1, y1, x2, y2, stroke=LINE, sw=1.5, extra=""):
        self.add(f'<line x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}" stroke="{stroke}" '
                 f'stroke-width="{sw}" {extra}/>')

    def badge(self, x, y, n, color=INK):
        self.add(f'<circle cx="{x}" cy="{y}" r="9" fill="{color}"/>')
        self.text(x, y + 4, n, 12, "#fff", True, "middle")

    def save(self, path):
        svg = (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {self.w} {self.h}" '
               f'width="{self.w}" height="{self.h}" role="img" aria-labelledby="t d" '
               f'font-family="Helvetica, Arial, \'Liberation Sans\', sans-serif">\n'
               f'<title id="t">{self.title}</title>\n<desc id="d">{self.desc}</desc>\n'
               '<defs><marker id="ar" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="7" '
               'markerHeight="7" orient="auto-start-reverse"><path d="M0 0L8 4L0 8z" '
               'fill="context-stroke"/></marker></defs>\n')
        if self.css:
            svg += ("<style>\n" + "\n".join(self.css)
                    + "\n@media (prefers-reduced-motion:reduce){*{animation:none!important}}\n"
                    "</style>\n")
        svg += (f'<rect x=".5" y=".5" width="{self.w - 1}" height="{self.h - 1}" rx="10" '
                f'fill="#fff" stroke="#d0d7de"/>\n' + "\n".join(self.body) + "\n</svg>\n")
        Path(path).write_text(svg)
        print(path, len(svg))


# ---------------------------------------------------------------- experiment
def experiment(path):
    T = 22
    p = Pic(800, 478, T, "One experiment: etcd on three nodes, and its leader is killed",
            "The load machine sends a write to the leader. The leader copies it to two followers. "
            "When two of three nodes have it on disk, it is committed. Then the leader is killed. "
            "The other two nodes elect a new leader and writes commit again.")
    KILL, ELECTED = 8.0, 13.0
    X = [84, 224, 364]                                    # node centres
    NY, NH, BUS = 190, 82, 300

    p.text(24, 34, "One experiment: etcd on three nodes, and its leader is killed", 17, bold=True)

    # load machine, client lines
    p.rect(24, 54, 496, 60, "#eaf3fa", BLUE)
    p.text(38, 79, "Load machine", 15, bold=True)
    p.text(38, 100, "runs the Java program, which sends writes on a fixed schedule", 13)
    for x in X:
        p.line(x, 114, x, NY)
    p.badge(62, 152, 1)
    p.badge(106, 152, 4)
    p.text(120, 157, "answer", 12, GREY)
    p.text(48, 157, "write", 12, GREY, anchor="end")

    # network under the nodes
    p.line(X[0], BUS, 503, BUS)
    for x in X:
        p.line(x, NY + NH, x, BUS)
    p.line(483, 268, 483, BUS)
    p.text(224, 320, "private network", 12, GREY, anchor="middle")
    p.badge(154, BUS, 2)

    # nodes 1 to 3
    for i, x in enumerate(X):
        p.rect(x - 60, NY, 120, NH, "#fff", INK, sw=1.4)
        if i == 0:                                        # dead look
            p.rect(x - 60, NY, 120, NH, "#fbe9e9", RED, sw=2,
                   extra='opacity="0" ' + p.between([(KILL + .7, T)]))
        p.text(x - 48, NY + 38, f"node {i + 1}", 14, bold=True)
        p.text(x - 48, NY + 55, f"10.0.0.{11 + i}", 12, GREY)
        # disk: outline always, filled when the write is saved
        dx, dy = x - 47, NY + 63
        d = f"M{dx} {dy + 2}v9c0 4 16 4 16 0v-9"
        top = f'<ellipse cx="{dx + 8}" cy="{dy + 2}" rx="8" ry="3"'
        p.add(f'<path d="{d}" fill="#fff" stroke="{GREY}"/>{top} fill="#fff" stroke="{GREY}"/>')
        on = {0: [(3.0, KILL)], 1: [(4.4, KILL), (15.0, T - .4)], 2: [(4.4, KILL), (15.6, T - .4)]}[i]
        p.add(f'<g opacity="0" {p.between(on)}><path d="{d}" fill="{GREEN}" stroke="{GREEN}"/>'
              f'{top} fill="#7cc4ae" stroke="{GREEN}"/></g>')
        p.text(dx + 22, dy + 12, "disk", 12, GREY)
        # role pill
        def pill(label, fill, ink, stroke, attr):
            w = 98 if len(label) > 8 else 64
            p.add(f'<g {attr}><rect x="{x - w / 2}" y="{NY - 11}" width="{w}" height="22" rx="11" '
                  f'fill="{fill}" stroke="{stroke}"/><text x="{x}" y="{NY + 4}" font-size="12" '
                  f'font-weight="700" text-anchor="middle" fill="{ink}">{label}</text></g>')
        if i == 0:
            pill("leader", BLUE, "#fff", BLUE, p.between([(0, KILL + .7)]))
            pill("killed", RED, "#fff", RED, 'opacity="0" ' + p.between([(KILL + .7, T)]))
        elif i == 1:
            pill("follower", "#fff", GREY, LINE, p.between([(0, KILL + 1.9)]))
            pill("asks for votes", ORANGE, "#fff", ORANGE,
                 'opacity="0" ' + p.between([(KILL + 1.9, ELECTED - .3)]))
            pill("leader", BLUE, "#fff", BLUE, 'opacity="0" ' + p.between([(ELECTED - .3, T)]))
        else:
            pill("follower", "#fff", GREY, LINE, "")
    p.badge(X[1] + 42, NY + 70, 3)
    p.badge(X[2] + 42, NY + 70, 3)
    p.badge(X[0] + 42, NY + 70, 3)

    # nodes 4 to 7
    for k, (x, y) in enumerate([(446, 190), (486, 190), (446, 232), (486, 232)]):
        p.rect(x, y, 34, 36, PALE, "#d0d7de", 5)
        p.text(x + 17, y + 23, str(k + 4), 13, GREY, anchor="middle")
    p.text(483, 178, "nodes 4 to 7", 12, GREY, anchor="middle")
    p.text(483, 320, "not in this run", 12, GREY, anchor="middle")

    # right column: monitoring, steps
    p.rect(548, 54, 228, 60, PALE, LINE)
    p.text(562, 79, "Monitoring server", 15, bold=True)
    p.text(562, 100, "reads all machines every 5 s", 13)
    steps = ["A write leaves on schedule", "The leader copies it", "Each node saves it to disk",
             "2 of 3 saved it: committed", "The leader is killed", "The others elect a new one",
             "Writes commit again"]
    at = [(0, 1.8), (1.8, 4.2), (4.2, 5.8), (5.8, KILL), (KILL, KILL + 1.8),
          (KILL + 1.8, ELECTED), (ELECTED, T)]
    for i, (s, span) in enumerate(zip(steps, at)):
        y = 142 + i * 28
        p.rect(548, y - 14, 228, 27, "#fff1c2", "none", 6, 0, 'opacity="0" ' + p.between([span]))
        p.badge(562, y, i + 1, RED if i == 4 else INK)
        p.text(579, y + 5, s, 14)

    # messages, normal write
    L, B = 114, BUS
    p.dot([(.3, 76, L), (1.6, 76, NY)])
    p.dot([(1.9, 84, NY + NH), (2.3, 84, B), (3.4, 224, B), (3.8, 224, NY + NH)])
    p.dot([(1.9, 84, NY + NH), (2.3, 84, B), (3.8, 364, B), (4.2, 364, NY + NH)])
    p.dot([(4.8, 224, NY + NH), (5.0, 224, B), (5.6, 84, B), (5.8, 84, NY + NH)], GREEN)
    p.dot([(5.0, 364, NY + NH), (5.2, 364, B), (6.4, 84, B), (6.6, 84, NY + NH)], GREEN)
    p.dot([(6.0, 92, NY), (7.2, 92, L)], GREEN)
    # kill, a write that finds no leader, the vote
    p.dot([(KILL, 84, L), (KILL + .7, 84, NY)], RED, 8)
    p.dot([(9.9, 364, L), (10.9, 364, NY)], GREY)
    p.dot([(10.0, 224, NY + NH), (10.3, 224, B), (11.0, 364, B), (11.3, 364, NY + NH)], ORANGE)
    p.dot([(11.6, 364, NY + NH), (11.9, 364, B), (12.5, 224, B), (12.8, 224, NY + NH)], ORANGE)
    # a write with the new leader
    for t in (13.2, 18.0):
        p.dot([(t, 224, L), (t + .9, 224, NY)])
        p.dot([(t + 1.1, 224, NY + NH), (t + 1.3, 224, B), (t + 2.0, 364, B), (t + 2.2, 364, NY + NH)])
        p.dot([(t + 2.5, 364, NY + NH), (t + 2.7, 364, B), (t + 3.3, 224, B), (t + 3.5, 224, NY + NH)], GREEN)
        p.dot([(t + 3.6, 224, NY), (t + 4.0, 224, L)], GREEN)

    # the record of the run
    x0, xk, xr, x1 = 150, 344, 560, 772
    p.line(24, 338, 776, 338, "#d0d7de", 1)
    p.add(f'<rect x="{xk}" y="350" width="{xr - xk}" height="92" fill="#fbe9e9"/>')
    p.text(24, 370, "writes planned", 13)
    p.text(24, 410, "writes committed", 13)
    for k in range(56):
        x = round(x0 + 11.3 * k, 1)
        dead = xk < x < xr
        p.line(x, 358, x, 374, INK, 2)
        if not dead:
            p.line(x, 398, x, 414, GREEN, 4)
    p.line(xk + 4, 406, xr - 4, 406, RED, 1.6, 'marker-start="url(#ar)" marker-end="url(#ar)"')
    p.text((xk + xr) / 2, 428, "time without commits", 13, RED, True, "middle")
    for bx, n, s, c in [(xk, 5, "leader killed", RED), (xk + 118, 6, "election", INK),
                        (xr, 7, "commits again", INK)]:
        p.badge(bx, 456, n, c)
        p.text(bx + 14, 461, s, 13)
    p.text(24, 461, "A drawing, not a measurement.", 12, GREY)
    head = [(0, x0 - 4), (KILL + .7, xk), (16.9, xr), (T, x1 + 2)]
    p.add(f'<g opacity="0" '
          + p.anim([(t, f"transform:translate({x}px,0);opacity:1") for t, x in head])
          + f'><line y1="350" y2="442" stroke="{BLUE}" stroke-width="2"/>'
          f'<path d="M-5 346h10l-5 7z" fill="{BLUE}"/></g>')
    p.save(path)


# ------------------------------------------------------------------ topology
def topology(path):
    p = Pic(800, 350, 1, "The nine machines of one deployment",
            "One load machine, one monitoring server and seven nodes in one private network. "
            "etcd, Paxos and EPaxos use nodes 1 to 3, CometBFT nodes 1 to 4, the scaling tests "
            "5 or 7 nodes.")
    p.text(24, 32, "Nine machines on AWS, one private network", 17, bold=True)
    p.text(776, 32, "one system at a time, a fresh cluster for every run", 13, GREY, anchor="end")
    for x, fill, stroke, ip, lines in [
            (24, "#eaf3fa", BLUE, "10.0.0.20", ["Load machine", "m8id.2xlarge: 8 vCPU, 32 GB",
                                                "runs the Java program, keeps the results"]),
            (446, PALE, GREY, "10.0.0.21", ["Monitoring server", "t3.medium: 2 vCPU, 4 GB",
                                            "Prometheus and Grafana"])]:
        p.rect(x, 46, 330, 72, fill, stroke)
        p.text(x + 14, 68, lines[0], 15, bold=True)
        p.text(x + 316, 68, ip, 12, GREY, anchor="end")
        p.text(x + 14, 88, lines[1], 13)
        p.text(x + 14, 106, lines[2], 13)
    p.line(446, 84, 358, 84, GREY, 1.6, 'marker-end="url(#ar)"')
    p.text(402, 77, "reads", 12, GREY, anchor="middle")
    p.line(73, 168, 727, 168, GREY, 1.6)
    p.line(110, 119, 110, 167, BLUE, 2, 'marker-start="url(#ar)" marker-end="url(#ar)"')
    p.text(122, 139, "writes and answers", 13)
    p.text(122, 156, "start, kill and stop over SSH", 13)
    p.line(611, 119, 611, 167, GREY, 1.6, 'marker-end="url(#ar)"')
    p.text(623, 147, "reads every 5 s", 13)
    for i in range(7):
        x = 24 + i * 109
        p.line(x + 49, 168, x + 49, 180, GREY, 1.6)
        p.rect(x, 180, 98, 46, "#fff", INK, sw=1.4)
        p.text(x + 49, 199, f"node {i + 1}", 14, bold=True, anchor="middle")
        p.text(x + 49, 217, f"10.0.0.{11 + i}", 12, GREY, anchor="middle")
    p.text(776, 252, "each: m8id.large, 2 vCPU, 8 GB, NVMe disk", 13, GREY, anchor="end")
    bars = [(3, BLUE, "#eaf3fa", "etcd, Paxos, EPaxos: 3 nodes"),
            (4, ORANGE, "#fdefe6", "CometBFT: 4 nodes"),
            (7, GREY, PALE, "scaling tests: etcd with 5 and 7 nodes, CometBFT with 7")]
    for k, (n, c, fill, t) in enumerate(bars):
        y = 236 + k * 34
        p.rect(24, y, 109 * n - 11, 26, fill, c, 5)
        p.text(36, y + 18, t, 13, INK)
    p.save(path)


# ------------------------------------------------------------- four systems
def systems(path):
    T, H = 16, 8.0                                       # H: second half starts
    p = Pic(800, 498, T, "How each system commits a write, and what makes it slow or stop",
            "etcd and Paxos have one leader and need two of three nodes. EPaxos has no leader. "
            "CometBFT votes on blocks and needs three of four validators.")
    R = 17

    top = []                                             # nodes hide the dots that reach them

    def node(cx, cy, label, lead=None, dead=None):
        start = len(p.body)
        p.add(f'<circle cx="{cx}" cy="{cy}" r="{R}" fill="#fff" stroke="{INK}" stroke-width="1.4"/>')
        if lead:
            still = "" if lead[0][0] <= 0 else 'opacity="0" '
            p.add(f'<circle cx="{cx}" cy="{cy}" r="{R}" fill="{BLUE}" {still}{p.between(lead)}/>')
        if dead:
            p.add(f'<g opacity="0" {p.between([(dead, T)])}><circle cx="{cx}" cy="{cy}" r="{R}" '
                  f'fill="#fbe9e9" stroke="{RED}" stroke-width="2"/><path d="M{cx - 24} {cy - 24}L'
                  f'{cx + 24} {cy + 24}M{cx + 24} {cy - 24}L{cx - 24} {cy + 24}" stroke="{RED}" '
                  'stroke-width="3"/></g>')
        # number: white while the node leads
        p.text(cx, cy + 5, label, 14, INK, True, "middle",
               p.anim(_ink(lead, dead)) if lead else "")
        if lead and lead[0][0] <= 0:
            p.body[-1] = p.body[-1].replace(f'fill="{INK}"', 'fill="#fff"')
        top.extend(p.body[start:])
        del p.body[start:]

    def _ink(lead, dead):
        f, w, b = [], "fill:#fff", f"fill:{INK}"
        on = lambda t: any(a <= t < z for a, z in lead)
        f.append((0, w if on(0) else b))
        for a, z in lead:
            if a > 0:
                f += [(a, b), (a + .2, w)]
            if z < T:
                f += [(z, w), (z + .2, b)]
        f.append((T, w if on(T - .01) else b))
        return f

    def panel(ox, oy, title, kind, a, b):
        p.rect(ox, oy, 372, 216, PALE, "#d0d7de", 8)
        p.text(ox + 14, oy + 25, title, 15, bold=True)
        p.text(ox + 358, oy + 25, kind, 13, GREY, anchor="end")
        p.rect(ox + 14, oy + 82, 48, 26, "#eaf3fa", BLUE, 5)
        p.text(ox + 38, oy + 99, "client", 12, INK, anchor="middle")
        for k, (s, span) in enumerate([(a, (0, H)), (b, (H, T))]):
            y = oy + 158 + k * 27
            p.rect(ox + 8, y - 1, 356, 25, "#fff1c2", "none", 5, 0, 'opacity="0" ' + p.between([span]))
            p.text(ox + 14, y + 16, s, 13)

    def leader_panel(ox, oy, elects):
        A, B_, C = (ox + 160, oy + 100), (ox + 300, oy + 58), (ox + 300, oy + 130)
        cl = (ox + 62, oy + 95)
        for a, b in [(cl, A), (A, B_), (A, C), (B_, C)]:
            p.line(*a, *b, "#d0d7de")
        p.line(ox + 62, oy + 88, *B_, "#d0d7de")
        node(*A, "1", lead=[(0, H + .8)], dead=H + .8)
        node(*B_, "2", lead=[(H + 3.4, T)] if elects else None)
        node(*C, "3")
        p.dot([(.4, *cl), (1.6, A[0] - R, A[1])])
        for n in (B_, C):
            p.dot([(2.0, *A), (3.4, *n)])
            p.dot([(4.0, *n), (5.4, *A)], GREEN)
        p.dot([(5.7, A[0] - R, A[1]), (6.9, *cl)], GREEN)
        p.dot([(H, *cl), (H + .8, *A)], RED, 7)
        if elects:
            p.dot([(H + 1.8, *B_), (H + 2.4, *C)], ORANGE)
            p.dot([(H + 2.6, *C), (H + 3.2, *B_)], ORANGE)
            p.dot([(H + 4.0, ox + 62, oy + 88), (H + 5.0, *B_)])
            p.dot([(H + 5.1, *B_), (H + 5.7, *C)])
            p.dot([(H + 5.9, *C), (H + 6.5, *B_)], GREEN)
            p.dot([(H + 6.6, *B_), (H + 7.6, ox + 62, oy + 88)], GREEN)
        else:                                             # node 2 passes writes to the dead leader
            for t in (1.6, 3.6, 5.6):
                p.dot([(H + t, ox + 62, oy + 88), (H + t + .8, *B_), (H + t + 1.3, *A)], GREY)

    panel(20, 50, "etcd (Raft)", "one leader, on disk",
          "Commits when 2 of 3 nodes have the write on disk.",
          "Leader killed: the other two elect a new leader.")
    leader_panel(20, 50, True)
    panel(408, 50, "Paxos (Paxi)", "one leader, in memory",
          "Commits when 2 of 3 nodes have the write in memory.",
          "Leader killed: Paxi elects no other, writes stop.")
    leader_panel(408, 50, False)

    # EPaxos
    ox, oy = 20, 274
    panel(ox, oy, "EPaxos (Paxi)", "no leader, in memory",
          "Every node takes writes: one round trip to commit.",
          "Two writes to one key can need a second round trip.")
    N = [(ox + 160, oy + 95), (ox + 300, oy + 58), (ox + 300, oy + 130)]
    cl = [(ox + 62, oy + 95), (ox + 62, oy + 88), (ox + 62, oy + 102)]
    for a, b in [(cl[0], N[0]), (cl[1], N[1]), (cl[2], N[2]), (N[0], N[1]), (N[0], N[2]), (N[1], N[2])]:
        p.line(*a, *b, "#d0d7de")
    for i, n in enumerate(N):
        node(*n, str(i + 1))
    PURPLE = "#8A4F9E"
    # one write at each node, at the same time; it goes to both others, one reply is enough
    for i, c in enumerate([BLUE, ORANGE, PURPLE]):
        o = N[(i + 1) % 3]
        p.dot([(.4, *cl[i]), (1.8, *N[i])], c)
        p.dot([(2.2, *N[i]), (3.4, *o)], c)
        p.dot([(2.2, *N[i]), (3.4, *N[(i + 2) % 3])], c)
        p.dot([(3.7, *o), (4.9, *N[i])], c)
        p.dot([(5.3, *N[i]), (6.7, *cl[i])], GREEN)
    for i, c in enumerate([BLUE, ORANGE]):
        o = N[1 - i]
        p.dot([(H + .2, *cl[i]), (H + 1.2, *N[i])], c)
        for k in (0, 1):
            t = H + 1.4 + k * 2.2
            p.dot([(t, *N[i]), (t + .9, *o)], c)
            p.dot([(t, *N[i]), (t + .9, *N[2])], c)
            p.dot([(t + 1.1, *o), (t + 2.0, *N[i])], c)
        p.dot([(H + 6.0, *N[i]), (H + 7.2, *cl[i])], GREEN)

    # CometBFT
    ox, oy = 408, 274
    panel(ox, oy, "CometBFT", "proposer changes, on disk",
          "Writes go in blocks. A block needs 3 of 4 votes, twice.",
          "One node killed: 3 of 4 are enough, blocks continue.")
    N = [(ox + 160, oy + 58), (ox + 300, oy + 58), (ox + 300, oy + 130), (ox + 160, oy + 130)]
    cl = (ox + 62, oy + 90)
    p.line(*cl, *N[0], "#d0d7de")
    for i in range(4):
        for j in range(i):
            p.line(*N[i], *N[j], "#d0d7de")
    node(*N[0], "1", lead=[(0, H)])
    node(*N[1], "2", lead=[(H, T)])
    node(*N[2], "3", dead=H + .8)
    node(*N[3], "4")

    def block(t, prop, alive):
        others = [n for n in alive if n != prop]
        for n in others:
            p.dot([(t, *N[prop]), (t + .9, *N[n])])
        for v in (1.2, 2.3):                              # prevote, precommit
            for a in alive:
                for b in alive:
                    if a != b:
                        p.dot([(t + v, *N[a]), (t + v + .8, *N[b])], ORANGE, 4)
    p.dot([(.3, *cl), (1.3, *N[0])])
    block(1.7, 0, [0, 1, 2, 3])
    p.dot([(5.2, *N[0]), (6.4, *cl)], GREEN)
    p.dot([(H, *cl), (H + .8, *N[2])], RED, 7)
    p.dot([(H + 1.0, *cl), (H + 1.8, *N[0])])
    block(H + 2.2, 1, [0, 1, 3])
    p.dot([(H + 5.7, *N[0]), (H + 6.9, *cl)], GREEN)

    p.body += top
    p.text(20, 33, "How each system commits a write", 17, bold=True)
    p.add(f'<circle cx="566" cy="28" r="7" fill="{BLUE}"/>')
    p.text(579, 33, "leader or proposer", 13)
    p.add(f'<circle cx="712" cy="28" r="6" fill="{GREEN}"/>')
    p.text(724, 33, "answer", 13)
    p.save(path)


# ------------------------------------------------------------------- latency
def latency(path):
    p = Pic(800, 262, 1, "Why latency counts from the planned send time",
            "The system stops for 600 ms. With a fixed plan, six writes are late and all six are "
            "recorded. A client that waits for each answer records one late write.")
    p.text(24, 34, "Why latency counts from the planned send time", 17, bold=True)
    x0, u = 210, 44                                      # 100 ms = 44 px
    a, b = x0 + 3 * u, x0 + 9 * u
    p.add(f'<rect x="{a}" y="52" width="{b - a}" height="172" fill="#fbe9e9"/>')
    p.text((a + b) / 2, 68, "the system stops for 600 ms", 13, RED, True, "middle")
    y = 142
    p.text(24, y - 28, "This framework", 14, bold=True)
    p.text(24, y - 10, "one write every 100 ms,", 13)
    p.text(24, y + 7, "whatever the system does", 13)
    p.line(x0, y, x0 + 12.6 * u, y, GREY)
    for k in range(13):
        p.line(x0 + k * u, y - 7, x0 + k * u, y + 7, INK, 2)
    for k in range(3, 9):
        yy = y - 13 - (k - 3) * 9
        p.line(x0 + k * u, yy, b, yy, ORANGE, 5)
    p.text(b + 10, 101, "6 late writes recorded", 13, ORANGE, True)
    p.text(b + 10, 118, "600, 500, ... 100 ms", 13)
    y = 204
    p.text(24, y - 14, "A client that waits", 14, bold=True)
    p.text(24, y + 4, "for each answer", 13)
    p.line(x0, y, x0 + 12.6 * u, y, GREY)
    for k in range(13):
        if 4 <= k <= 8:
            p.line(x0 + k * u, y - 7, x0 + k * u, y + 7, LINE, 2, 'stroke-dasharray="3 3"')
        else:
            p.line(x0 + k * u, y - 7, x0 + k * u, y + 7, INK, 2)
    p.line(a, y - 14, b, y - 14, ORANGE, 5)
    p.text(b + 10, y - 28, "1 late write recorded", 13, ORANGE, True)
    p.text(b + 10, y - 12, "the other 5 were never sent", 13)
    p.text(24, 248, "An example with invented numbers, not a measurement.", 12, GREY)
    p.save(path)


# ================================================ one animation per experiment
PURPLE, AMBER = "#8A4F9E", "#fff1c2"
STEPS = {}                                               # -> steps.json


class Exp(Pic):
    """800 x 450, no text under 14 px. The steps of the experiment are listed
    under the drawing, and the current one is marked."""

    def __init__(self, T, title, note, desc):
        super().__init__(800, 450, T, title, desc)
        self.name = title.split(":")[0].replace(",", "").replace(" ", "-").lower() + "-"
        self.end = T - .4                                # everything leaves before the loop restarts
        self.text(20, 30, title, 18, bold=True)
        self.text(780, 30, note, 14, GREY, anchor="end")

    @contextmanager
    def when(self, *spans, still=True):
        """What is drawn inside is visible during the spans. still: also
        visible in the picture without animation."""
        k = len(self.body)
        yield
        part = "".join(self.body[k:])
        del self.body[k:]
        off = "" if still else 'opacity="0" '
        self.add(f'<g {off}{self.between(list(spans))}>{part}</g>')

    def num(self, x, y, n, color=INK):
        self.add(f'<circle cx="{x}" cy="{y}" r="10" fill="{color}"/>')
        self.text(x, y + 5, n, 14, "#fff", True, "middle")

    def steps(self, name, items):
        """items: [(end, ready, label, caption)]"""
        self.line(20, 361, 780, 361, "#d0d7de", 1)
        a = 0
        for i, (end, ready, label, _) in enumerate(items):
            x, y = 20 + 384 * (i // 3), 379 + 25 * (i % 3)
            with self.when((a, end), still=False):
                self.rect(x, y - 12, 376, 24, AMBER, "none", 6, 0)
            self.num(x + 13, y, i + 1)
            self.text(x + 30, y + 5, label, 14)
            a = end
        STEPS[name] = {"T": self.T, "steps": [{"t": r, "caption": c} for _, r, _, c in items]}

    def msg(self, t0, t1, a, b, color=BLUE, until=None, still=False, w=2.2, dash=None, r=6,
            again=None):
        """A message from a (at t0) to b (at t1). Its arrow stays until `until`,
        and is there again from `again` to the end."""
        (x1, y1), (x2, y2) = a, b
        until = until or self.end
        n = hypot(x2 - x1, y2 - y1)
        ux, uy = (x2 - x1) / n, (y2 - y1) / n
        ex, ey, n = x2 - 7 * ux, y2 - 7 * uy, n - 7
        off = "" if still else 'opacity="0" '
        spans = [(t1 - .1, until)] + ([(again, self.end)] if again else [])
        at = lambda o, d: f"opacity:{o};stroke-dashoffset:{d:.1f}"
        if dash:
            k = self.between(spans)
            self.add(f'<line x1="{x1:.1f}" y1="{y1:.1f}" x2="{ex:.1f}" y2="{ey:.1f}" stroke="{color}" '
                     f'stroke-width="{w}" stroke-dasharray="{dash}" {off}{k}/>')
        else:
            f = [(0, at(0, n)), (t0, at(0, n)), (t0 + .02, at(1, n)), (t1, at(1, 0)), (until, at(1, 0)),
                 (until + .2, at(0, 0))]
            if again:
                f += [(again, at(0, 0)), (again + .2, at(1, 0)), (self.end, at(1, 0)), (self.end + .2, at(0, 0))]
            f.append((self.T, at(0, 0)))
            self.add(f'<line x1="{x1:.1f}" y1="{y1:.1f}" x2="{ex:.1f}" y2="{ey:.1f}" stroke="{color}" '
                     f'stroke-width="{w}" stroke-dasharray="{n:.1f}" {off}{self.anim(f)}/>')
        hx, hy = x2 - 10 * ux, y2 - 10 * uy
        self.add(f'<path d="M{x2:.1f} {y2:.1f}L{hx - 5 * uy:.1f} {hy + 5 * ux:.1f}L{hx + 5 * uy:.1f} '
                 f'{hy - 5 * ux:.1f}z" fill="{color}" {off}{self.between(spans)}/>')
        self.dot([(t0, x1, y1), (t1, x2, y2)], color, r)

    def check(self, x, y, t, until=None, still=True, r=9):
        """The sign for `committed`."""
        with self.when((t, until or self.end), still=still):
            self.add(f'<circle cx="{x}" cy="{y}" r="{r}" fill="{GREEN}"/><path d="M{x - 4.5} {y}l3.2 3.6'
                     f'l6-7" fill="none" stroke="#fff" stroke-width="2.2"/>')

    def cross(self, x, y, s, w=3):
        self.add(f'<path d="M{x - s} {y - s}L{x + s} {y + s}M{x + s} {y - s}L{x - s} {y + s}" '
                 f'stroke="{RED}" stroke-width="{w}" stroke-linecap="round"/>')

    def pill(self, x, y, label, fill=BLUE, ink="#fff", stroke=None):
        w = 20 + 7.6 * len(label)
        self.rect(round(x - w / 2, 1), y - 12, round(w, 1), 24, fill, stroke or fill, 12)
        self.text(x, y + 5, label, 14, ink, True, "middle")

    def machine(self, x, y, name, note, roles=(), dead=None, w=124, h=56):
        """A node: roles = [(label, kind, span, still)]."""
        self.rect(x, y, w, h, "#fff", INK, sw=1.4)
        if dead:
            with self.when((dead, self.end), still=False):
                self.rect(x, y, w, h, "#fbe9e9", RED, sw=2)
        self.text(x + 12, y + 31, name, 15, bold=True)
        self.text(x + 12, y + 48, note, 14, GREY)
        for label, kind, span, still in roles:
            fill, ink, stroke = {"lead": (BLUE, "#fff", BLUE), "dead": (RED, "#fff", RED),
                                 "asks": (ORANGE, "#fff", ORANGE), "plain": ("#fff", GREY, LINE)}[kind]
            with self.when(span, still=still):
                self.pill(x + w / 2, y, label, fill, ink, stroke)

    def client(self, x, y, w=112, h=64):
        self.rect(x, y, w, h, "#eaf3fa", BLUE)
        self.text(x + 12, y + 28, "Load", 15, bold=True)
        self.text(x + 12, y + 48, "machine", 15, bold=True)

    def disk(self, x, y, spans, still=True, wait=()):
        """A disk 16 px wide. Green: the write is safe there. wait: flush runs."""
        d = f"M{x} {y + 2}v11c0 4 16 4 16 0v-11"
        top = f'<ellipse cx="{x + 8}" cy="{y + 2}" rx="8" ry="3"'
        self.add(f'<path d="{d}" fill="#fff" stroke="{GREY}"/>{top} fill="#fff" stroke="{GREY}"/>')
        for sp, c, c2, st in [(wait, ORANGE, "#f3b48c", False), (spans, GREEN, "#7cc4ae", still)]:
            if sp:
                with self.when(*sp, still=st):
                    self.add(f'<path d="{d}" fill="{c}" stroke="{c}"/>{top} fill="{c2}" stroke="{c}"/>')

    def save(self, path):
        """Own names in each file, so that a page can hold several of them inline."""
        super().save(path)
        own, s = self.name, Path(path).read_text()
        for i in ("t", "d", "ar", "tl"):
            s = s.replace(f'id="{i}"', f'id="{own}{i}"').replace(f"url(#{i})", f"url(#{own}{i})")
        Path(path).write_text(s.replace('labelledby="t d"', f'labelledby="{own}t {own}d"'))


def e1_load(path):
    p = Exp(27, "E1: How fast is normal operation?", "4 systems \u00d7 3 loads \u00d7 8 runs = 96 runs",
            "The same load machine drives etcd, Paxos, EPaxos and CometBFT with the same plan of writes, "
            "at 25, 75 and 100 percent of the highest rate that each system holds. After a warm-up of "
            "60 seconds it records the latency of each write, from its planned time, and the committed "
            "writes per second.")
    # the load machine and its plan
    p.rect(20, 44, 760, 66, "#eaf3fa", BLUE)
    p.text(34, 70, "Load machine", 16, bold=True)
    p.text(34, 93, "one client for all four systems", 14)
    p.text(772, 64, "the plan: a fixed time and a key for each write", 14, anchor="end")
    keys = [412, 87, 903, 251, 6, 733, 518, 164, 990, 45, 377, 620, 208]
    for k, key in enumerate(keys):
        x = 270 + 39 * k
        with p.when((.5 + .22 * k, p.end)):
            p.rect(x, 74, 34, 24, "#fff", BLUE, 4)
            p.text(x + 17, 91, key, 14, anchor="middle")
    # four systems
    slot, levels = 1.05, [(4.4, 25, 1), (8.8, 75, 3), (13.2, 100, 4)]
    G = 153                                              # length of a gauge at 100 %
    for i, (name, n, entry) in enumerate([("etcd", 3, "enters at each node in turn"),
                                          ("Paxos", 3, "enters at node 1, the leader"),
                                          ("EPaxos", 3, "enters at each node in turn"),
                                          ("CometBFT", 4, "enters at each node in turn")]):
        x0 = 20 + 192 * i
        p.rect(x0, 126, 184, 184, PALE, "#d0d7de", 8)
        with p.when(*[(t + slot * i, t + slot * (i + 1) - .1) for t, _, _ in levels], still=False):
            p.rect(x0, 126, 184, 184, "none", BLUE, 8, 3)
        xs = [x0 + 92 + 44 * (k - (n - 1) / 2) for k in range(n)]
        for k, x in enumerate(xs):
            if i != 1 or k == 0:
                p.line(x, 110, x, 144, BLUE, 1.6)
        nodes = [xs[0]] * 4 if i == 1 else [xs[k % n] for k in range(4)]
        for t, _, m in levels:
            for k in range(m):
                s = t + slot * i + .1 + k * .17
                p.dot([(s, nodes[k], 110), (s + .3, nodes[k], 146)])
        for k, x in enumerate(xs):
            p.add(f'<circle cx="{x}" cy="160" r="16" fill="#fff" stroke="{INK}" stroke-width="1.4"/>')
            p.text(x, 165, k + 1, 14, bold=True, anchor="middle")
        p.text(x0 + 12, 202, name, 16, bold=True)
        p.text(x0 + 172, 202, f"{n} nodes", 14, GREY, anchor="end")
        p.text(x0 + 92, 224, entry.replace("enters at ", "to ").replace("each node", "all nodes"),
               14, anchor="middle")
        gx = x0 + 14
        p.rect(gx, 238, G, 18, "#fff", GREY, 3)
        f, last = [(0, 0)], 0
        for t, lv, _ in levels:
            s = t + slot * i
            f += [(s + .1, last), (s + .7, lv)]
            last = lv
        f += [(p.end, 100), (p.end + .2, 0), (p.T, 0)]
        p.add(f'<rect x="0" y="238" width="{G}" height="18" rx="3" fill="{BLUE}" fill-opacity=".45" '
              f'transform="translate({gx} 0)" '
              + p.anim([(t, f"transform:translate({gx}px,0) scale({v / 100},1)") for t, v in f]) + '/>')
        for lv, a in [(25, "middle"), (75, "middle"), (100, "middle")]:
            x = gx + G * lv / 100
            p.line(x, 234, x, 260, INK, 2)
            p.text(min(x, x0 + 163), 276, f"{lv}", 14, anchor=a)
        p.text(x0 + 92, 299, "% of its own r_max", 14, GREY, anchor="middle")
    # one run, one write
    p.rect(20, 320, 116, 30, "#fff", GREY, 4, 1.2, 'stroke-dasharray="4 3"')
    p.text(78, 340, "60 s warm-up", 14, GREY, anchor="middle")
    p.rect(140, 320, 196, 30, "#e3f3ee", GREEN, 4)
    p.text(238, 340, "at least 120 s measured", 14, anchor="middle")
    with p.when((17.6, 22.0), still=False):
        p.rect(16, 316, 324, 38, "none", ORANGE, 6, 3)
    p.text(362, 340, "one write:", 14, bold=True)
    p.text(440, 340, "planned", 14)
    p.text(780, 340, "committed", 14, GREEN, True, "end")
    p.line(496, 335, 702, 335, LINE, 2)
    p.msg(22.4, 24.0, (496, 335), (704, 335), GREEN, still=True, w=3)
    p.text(600, 328, "latency", 14, GREEN, True, "middle")
    p.steps("e1-load", [
        (4.4, 3.9, "One plan: when to write, and which key", "The plan fixes the time and the key of every "
         "write, in the same way for all four systems."),
        (8.8, 8.6, "Load 1: 25 % of what each system holds", "Each system gets 25 % of its own r_max, the "
         "highest rate that it holds."),
        (13.2, 13.0, "Load 2: 75 %, the main comparison", "At 75 % the systems are loaded but not at the "
         "edge: this is the main comparison."),
        (17.6, 17.4, "Load 3: 100 %, does the rate hold?", "At 100 % the test is whether each system still "
         "holds its r_max."),
        (22.0, 21.0, "The first 60 seconds do not count", "Each run is on a fresh cluster, and its first 60 "
         "seconds do not count."),
        (27, 25.6, "Recorded: latency, commits per second", "Recorded: the latency of each write from its "
         "planned time, and the commits per second."),
    ])
    p.save(path)


def e2_disk_routing(path):
    p = Exp(31, "E2: What do disk and routing cost?", "etcd, 3 nodes, 75 % of r_max, 8 runs per variant",
            "Three variants of etcd. In the baseline, two of three writes reach a follower, which forwards "
            "them to the leader, and every node flushes the write to disk before it answers. Variant E2a "
            "answers without the flush. In variant E2b the client sends every write to the leader.")

    def panel(k, title, sub, parts, last):
        x = 20 + 256 * k
        p.rect(x, 44, 248, 308, PALE, "#d0d7de", 8)
        p.text(x + 12, 66, title, 15, bold=True)
        p.text(x + 12, 86, sub, 14, GREY)
        p.rect(x + 12, 100, 60, 26, "#eaf3fa", BLUE, 5)
        p.text(x + 42, 118, "client", 14, anchor="middle")
        gx = x + 12
        for w, s, t in parts:                            # the parts of the latency
            if t is None:
                p.rect(gx, 284, w, 26, "none", GREY, 4, 1.4, 'stroke-dasharray="4 3"')
                p.text(gx + w / 2, 302, s, 14, GREY, anchor="middle", extra='text-decoration="line-through"')
            else:
                p.rect(gx, 284, w, 26, "#fff", LINE, 4)
                p.text(gx + w / 2, 302, s, 14, GREY, anchor="middle")
                with p.when((t, p.end)):
                    p.rect(gx, 284, w, 26, "#d6e8f4", BLUE, 4)
                    p.text(gx + w / 2, 302, s, 14, anchor="middle")
            gx += w + 4
        p.text(x + 12, 336, last, 14)
        return x

    def nodes(x, saved, wait, never=False):
        for nx, ny, n, role in [(144, 112, 1, "leader"), (12, 214, 2, "follower"), (144, 214, 3, "follower")]:
            lead = n == 1
            p.rect(x + nx, ny, 92, 50, "#fff", BLUE if lead else INK, sw=2.4 if lead else 1.3)
            p.text(x + nx + 9, ny + 21, f"node {n}", 14, bold=True)
            p.text(x + nx + 9, ny + 40, role, 14, BLUE if lead else GREY, lead)
            t0, t1 = (wait[0] - .9, wait[1] - .9) if lead else wait
            if never:
                p.disk(x + nx + 70, ny + 8, [])
            else:
                p.disk(x + nx + 70, ny + 8, [(t1, saved)], wait=[(t0, t1)])

    A = lambda x: (x + 34, 126)                          # client, down to node 2
    F2, F1 = (lambda x: (x + 84, 213)), (lambda x: (x + 143, 146))    # forward, node 2 -> 1
    C1, C2 = (lambda x: (x + 156, 163)), (lambda x: (x + 105, 226))   # copy, node 1 -> 2
    D1, D3 = (lambda x: (x + 180, 163)), (lambda x: (x + 180, 213))   # copy, node 1 -> 3
    E3, E1 = (lambda x: (x + 206, 213)), (lambda x: (x + 206, 163))   # answer, node 3 -> 1

    # E1 baseline
    x = panel(0, "E1: the baseline", "flush, and all nodes in turn",
              [(60, "forward", 3.2), (46, "copy", 6.2), (46, "flush", 7.6), (60, "answer", 12.0)],
              "2 of 3 writes reach a follower first")
    p.msg(.6, 1.6, A(x), (x + 34, 213), until=4.8, still=True, again=26.8)
    p.msg(2.0, 3.2, F2(x), F1(x), until=4.8, still=True, again=26.8)
    p.msg(5.2, 6.2, C1(x), C2(x), until=9.4)
    p.msg(5.2, 6.2, D1(x), D3(x), until=9.4, still=True, again=26.8)
    p.msg(7.8, 8.8, F2(x), F1(x), GREEN, until=9.4)
    p.msg(7.8, 8.8, E3(x), E1(x), GREEN, until=9.4)
    p.msg(10.0, 10.9, C1(x), C2(x), GREEN, until=13.6)
    p.msg(11.1, 12.0, (x + 58, 213), (x + 58, 127), GREEN, until=13.6, still=True, again=26.8)
    nodes(x, 13.6, (6.4, 7.6))
    p.check(x + 236, 112, 9.4, 13.6)
    # E2a
    x = panel(1, "E2a: no wait for the disk", "one change: no flush",
              [(60, "forward", 16.0), (46, "copy", 17.4), (46, "flush", None), (60, "answer", 20.0)],
              "in the page cache, not flushed")
    p.msg(14.0, 14.8, A(x), (x + 34, 213), until=20.6, still=True, again=26.8)
    p.msg(15.1, 16.0, F2(x), F1(x), until=17.4, still=True, again=26.8)
    p.msg(16.4, 17.3, C1(x), C2(x), until=18.7)
    p.msg(16.4, 17.3, D1(x), D3(x), until=20.6, still=True, again=26.8)
    p.msg(17.6, 18.4, F2(x), F1(x), GREEN, until=20.6)
    p.msg(17.6, 18.4, E3(x), E1(x), GREEN, until=20.6)
    p.msg(18.8, 19.3, C1(x), C2(x), GREEN, until=20.6)
    p.msg(19.4, 20.0, (x + 58, 213), (x + 58, 127), GREEN, until=20.6, still=True, again=26.8)
    nodes(x, 0, (0, 0), never=True)
    p.check(x + 236, 112, 18.6, 20.6)
    # E2b
    x = panel(2, "E2b: only to the leader", "one change: the route",
              [(60, "forward", None), (46, "copy", 22.9), (46, "flush", 23.9), (60, "answer", 26.0)],
              "no write is forwarded")
    p.msg(20.9, 21.7, (x + 73, 107), (x + 143, 124), until=26.4, still=True, again=26.8)
    p.msg(22.0, 22.9, C1(x), C2(x), until=26.4, still=True, again=26.8)
    p.msg(22.0, 22.9, D1(x), D3(x), until=26.4, still=True, again=26.8)
    p.msg(24.0, 24.8, F2(x), F1(x), GREEN, until=26.4)
    p.msg(24.0, 24.8, E3(x), E1(x), GREEN, until=26.4)
    p.msg(25.1, 26.0, (x + 143, 140), (x + 66, 127), GREEN, until=26.4, still=True, again=26.8)
    nodes(x, 26.4, (23.0, 23.9))
    p.check(x + 236, 112, 24.9, 26.4)
    with p.when((26.8, p.end), still=False):
        for k in range(3):
            p.rect(26 + 256 * k, 278, 236, 38, "none", ORANGE, 6, 3)
    p.steps("e2-disk-routing", [
        (4.8, 4.4, "E1: a follower forwards the write", "In the baseline, two of three writes reach a "
         "follower, which forwards them to the leader."),
        (9.4, 9.1, "E1: copy, flush to disk, then confirm", "The leader copies the write, and each node "
         "flushes it to disk before it confirms."),
        (13.6, 13.0, "E1: 2 of 3 on disk: committed, answer", "Two of three nodes have it on disk: it is "
         "committed, and the client gets its answer."),
        (20.6, 20.4, "E2a: the same way, without the flush", "Variant E2a: the nodes confirm without "
         "waiting for the disk."),
        (26.4, 26.2, "E2b: straight to the leader", "Variant E2b: every write goes straight to the leader, "
         "so nothing is forwarded."),
        (31, 29.6, "The difference to E1 estimates the cost", "Each variant drops one part, so the difference to "
         "E1 estimates the cost of that part."),
    ])
    p.save(path)


def e3_cluster_size(path):
    p = Exp(30, "E3: What does a larger cluster cost?", "each size at 100 % of its own r_max, 8 runs per cell",
            "etcd with 3, 5 and 7 nodes and CometBFT with 4 and 7. With more nodes the leader of etcd sends "
            "more copies and waits for a larger majority, and in CometBFT every vote must reach more nodes. "
            "In return, the cluster survives more failures.")
    top = []

    def cluster(k, row, n, bft):
        """Draws one cell; returns the node centres, node 0 is leader or proposer."""
        x, y = 20 + 256 * k, 44 + 156 * row
        p.rect(x, y, 248, 150, PALE, "#d0d7de", 8)
        p.text(x + 12, y + 22, f"{'CometBFT' if bft else 'etcd'}, {n} nodes", 15, bold=True)
        cx, cy, r = x + 66, y + 91, 43
        m = n if bft else n - 1
        a0 = {2: 0, 4: -pi / 4, 6: 0, 7: -pi / 2}.get(m, -pi / 4) if not bft else (-3 * pi / 4 if n == 4 else -pi / 2)
        ring = [(cx + r * cos(a0 + 2 * pi * i / m), cy + r * sin(a0 + 2 * pi * i / m)) for i in range(m)]
        return x, y, (ring if bft else [(cx, cy)] + ring)

    def disc(c, lead, green, dead, still_green=True):
        cx, cy = round(c[0], 1), round(c[1], 1)
        k = len(p.body)
        p.add(f'<circle cx="{cx}" cy="{cy}" r="12" fill="#fff" stroke="{INK}" stroke-width="1.4"/>')
        if green:
            with p.when(*green, still=still_green):
                p.add(f'<circle cx="{cx}" cy="{cy}" r="12" fill="{GREEN}"/><path d="M{cx - 5} {cy}l3.6 4'
                      'l6.6-8" fill="none" stroke="#fff" stroke-width="2.4"/>')
        if lead:
            p.add(f'<circle cx="{cx}" cy="{cy}" r="15" fill="none" stroke="{BLUE}" stroke-width="3"/>')
        if dead:
            with p.when(dead, still=False):
                p.add(f'<circle cx="{cx}" cy="{cy}" r="12" fill="#fbe9e9" stroke="{RED}" stroke-width="1.6"/>')
                p.cross(cx, cy, 9)
        top.extend(p.body[k:])
        del p.body[k:]

    def facts(x, y, rows):
        for i, (s, t, bold) in enumerate(rows):
            with p.when((t, p.end)):
                p.text(x + 134, y + 65 + 27 * i, s, 14, bold=bold)

    FAIL = 20.4
    for k, n in enumerate([3, 5, 7]):
        x, y, c = cluster(k, 0, n, False)
        f = (n - 1) // 2
        for i in range(1, n):
            p.line(*c[0], *c[i], "#d0d7de", 1.6)
            a, b = _cut(c[0], c[i], 16, 13)
            p.msg(1.0, 2.4, a, b, until=9.6, still=True)
        for i in range(n):
            q = i <= f
            disc(c[i], i == 0, [(6.0 if i else 5.6, p.end)] if q else None,
                 None if q else (FAIL, p.end))
        facts(x, y, [(f"{n - 1} copies", 2.6, False), (f"needs {f + 1} of {n}", 6.4, True),
                     (f"{f} may crash", FAIL + .8, False)])
    for k, n in enumerate([4, 7]):
        x, y, c = cluster(k, 1, n, True)
        f = (n - 1) // 3
        for i in range(n):
            for j in range(i):
                p.line(*c[i], *c[j], "#d0d7de", 1.2)
        for i in range(1, n):
            a, b = _cut(c[0], c[i], 16, 13)
            p.msg(10.4, 11.8, a, b, until=14.6)
        for t in (15.2, 17.4):                           # prevote, precommit
            with p.when((t, t + 1.6), still=t < 16):
                for i in range(n):
                    for j in range(i):
                        a, b = _cut(c[i], c[j], 13, 13)
                        p.line(*[round(v, 1) for v in a + b], ORANGE, 2.4)
        q = n - f
        for i in range(n):
            ok = i < q
            disc(c[i], i == 0, [(16.0, 16.8), (18.2, p.end)] if ok else None,
                 None if ok else (FAIL, p.end))
        facts(x, y, [(f"2 \u00d7 {n * (n - 1)} votes", 17.0, False), (f"needs {q} of {n}", 18.4, True),
                     (f"{f} may be faulty", FAIL + .8, False)])
    p.body += top
    # how to read it
    x = 532
    p.rect(x, 200, 248, 150, "#fff", "#d0d7de", 8)
    p.add(f'<circle cx="{x + 22}" cy="222" r="8" fill="#fff" stroke="{BLUE}" stroke-width="3"/>')
    p.text(x + 40, 227, "leader, or proposer of a block", 14)
    p.add(f'<circle cx="{x + 22}" cy="248" r="10" fill="{GREEN}"/><path d="M{x + 17.5} 248l3.2 3.6l6-7" '
          'fill="none" stroke="#fff" stroke-width="2.2"/>')
    p.text(x + 40, 253, "part of the quorum", 14)
    p.line(x + 12, 275, x + 32, 275, ORANGE, 3)
    p.text(x + 40, 280, "votes: each to all others, twice", 14)
    p.text(x + 12, 309, "faulty = dead, or even lying", 14)
    p.text(x + 12, 335, "one block holds many writes", 14)
    with p.when((25.4, p.end), still=False):
        for k in range(3):
            p.rect(20 + 256 * k, 44, 248, 150, "none", ORANGE, 8, 3)
        for k in range(2):
            p.rect(20 + 256 * k, 200, 248, 150, "none", ORANGE, 8, 3)
    p.steps("e3-cluster-size", [
        (5.2, 4.6, "etcd: the leader copies to all others", "etcd: the leader sends each write to every "
         "other node, so 2, 4 or 6 copies."),
        (9.8, 9.0, "etcd: a majority must have it on disk", "A write commits when a majority has it on "
         "disk: 2 of 3, 3 of 5, 4 of 7."),
        (14.8, 13.6, "CometBFT: one node proposes a block", "CometBFT: one node sends a block with many "
         "writes to all the others."),
        (20.0, 19.0, "CometBFT: all vote to all, twice", "Every node votes twice and each vote must reach "
         "all: 3 of 4 or 5 of 7 must agree."),
        (25.2, 24.2, "The gain: more failures survived", "The gain of a larger cluster: the rest still "
         "forms a quorum after more failures."),
        (30, 28.6, "Measured: latency and r_max per size", "Each size runs at 100 % of its own r_max; the "
         "smallest sizes come from E1."),
    ])
    p.save(path)


def _cut(a, b, ra, rb):
    """The line from a to b without the ra and rb pixels inside the nodes."""
    n = hypot(b[0] - a[0], b[1] - a[1])
    ux, uy = (b[0] - a[0]) / n, (b[1] - a[1]) / n
    return (a[0] + ra * ux, a[1] + ra * uy), (b[0] - rb * ux, b[1] - rb * uy)


def e4_one_key(path):
    p = Exp(32, "E4: What do writes to one key cost?", "one shared rate, 3 nodes, 20 runs per cell",
            "Paxos and EPaxos with 0 and with 50 percent of the writes on one key. Paxos needs one round "
            "trip in both cases, because one leader orders all writes. EPaxos needs one round trip when "
            "the keys differ, and a second one when another node reports a write to the same key.")

    def panel(col, row, title):
        x, y = 20 + 384 * col, 44 + 157 * row
        p.rect(x, y, 376, 151, PALE, "#d0d7de", 8)
        p.text(x + 12, y + 21, title, 15, bold=True)
        Y = [y + 53, y + 83, y + 113]
        for k, ly in enumerate(Y):
            p.text(x + 12, ly + 5, f"node {k + 1}", 14)
            p.line(x + 62, ly, x + 364, ly, GREY, 1.4)
        return x, y, Y

    def tag(x, y, s, t, color, dash=False):
        with p.when((t, p.end)):
            p.rect(x - 21, y - 11, 42, 22, "#fff", color, 4, 2, 'stroke-dasharray="4 2"' if dash else "")
            p.text(x, y + 5, s, 14, color, True, "middle")

    def trip(x0, x1, y, s, t, color=INK):
        with p.when((t, p.end)):
            p.line(x0, y, x1, y, color, 1.6)
            p.line(x0, y - 4, x0, y + 4, color, 1.6)
            p.line(x1, y - 4, x1, y + 4, color, 1.6)
            p.text((x0 + x1) / 2, y + 17, s, 14, color, True, "middle")

    def note(x, y, s, t):
        with p.when((t, p.end)):
            p.text(x + 364, y + 143, s, 14, anchor="end")

    def third(a, b, t, color, dash=""):                  # the copy whose answer is not needed
        with p.when((t, p.end)):
            p.line(*a, *b, color, 1.2, f'stroke-opacity=".6" stroke-dasharray="{dash}"' if dash
                   else 'stroke-opacity=".6"')

    def paxos(row, title, t, k2, why):
        x, y, Y = panel(0, row, title)
        for q, (sx, c, dash) in enumerate([(x + 110, BLUE, None), (x + 246, PURPLE, "5 3")]):
            u = t + 1.0 + .9 * q
            p.msg(u, u + .9, (sx, Y[0]), (sx + 24, Y[1]), c, still=True, dash=dash, r=5)
            p.msg(u, u + 1.1, (sx, Y[0]), (sx + 72, Y[2]), c, still=True, dash=dash, r=5)
            p.msg(u + 1.0, u + 1.9, (sx + 30, Y[1]), (sx + 68, Y[0]), c, still=True, dash=dash, r=5)
            p.check(sx + 78, Y[0], u + 2.0)
            tag(sx - 21, Y[0], "x=5" if q == 0 else k2, t + .2 + .4 * q, c, q == 1)
        trip(x + 110, x + 178, y + 126, "one round trip", t + 3.0)
        note(x, y, why, t + 3.4)

    paxos(0, "Paxos: 0 % of the writes on one key", .4, "y=7", "the leader orders all")
    paxos(1, "Paxos: 50 % of the writes on one key", 11.4, "x=7", "the leader orders all")

    # EPaxos, different keys: each node leads its own write, one equal answer is enough
    x, y, Y = panel(1, 0, "EPaxos: 0 % of the writes on one key")
    t, a = 5.4, x + 110
    for (y0, y1, y2), c, dash in [((Y[0], Y[1], Y[2]), BLUE, None), ((Y[2], Y[1], Y[0]), PURPLE, "5 3")]:
        third((a, y0), (a + 100, y2), t + 2.0, c, dash or "")
        p.msg(t + 1.0, t + 2.0, (a, y0), (a + 28, y1), c, still=True, dash=dash, r=5)
        p.msg(t + 2.2, t + 3.2, (a + 34, y1), (a + 74, y0), c, still=True, dash=dash, r=5)
        p.check(a + 84, y0, t + 3.3)
    tag(a - 21, Y[0], "x=5", t + .2, BLUE)
    tag(a - 21, Y[2], "y=7", t + .2, PURPLE, True)
    trip(a, a + 74, y + 126, "one round trip", t + 3.4)
    note(x, y, "every node takes writes", t + 3.6)

    # EPaxos, one key: the write that comes second needs a second round trip
    x, y, Y = panel(1, 1, "EPaxos: 50 % of the writes on one key")
    t, t2, a = 16.2, 21.6, x + 122
    p.msg(t + .6, t + 1.4, (a - 14, Y[2]), (a + 14, Y[1]), PURPLE, still=True, dash="5 3", r=5)
    third((a, Y[0]), (a + 100, Y[2]), t + 2.8, BLUE)
    p.msg(t + 1.8, t + 2.8, (a, Y[0]), (a + 28, Y[1]), BLUE, still=True, r=5)
    p.msg(t + 3.2, t + 4.2, (a + 34, Y[1]), (a + 74, Y[0]), ORANGE, still=True, r=5, w=3)
    b = a + 126
    p.msg(t2 + .4, t2 + 1.4, (b, Y[0]), (b + 24, Y[1]), BLUE, still=True, r=5)
    p.msg(t2 + .4, t2 + 1.6, (b, Y[0]), (b + 72, Y[2]), BLUE, still=True, r=5)
    p.msg(t2 + 1.8, t2 + 2.8, (b + 30, Y[1]), (b + 68, Y[0]), BLUE, still=True, r=5)
    p.check(b + 78, Y[0], t2 + 2.9)
    tag(a - 35, Y[2], "x=7", t + .2, PURPLE, True)
    tag(a - 21, Y[0], "x=5", t + 1.2, BLUE)
    with p.when((t + 3.0, p.end)):
        p.text(a + 66, Y[0] + 21, "sees x=7", 14, ORANGE, True)
    trip(a, a + 74, y + 126, "round trip 1", t + 4.3)
    trip(b, b + 68, y + 126, "round trip 2", t2 + 3.0, ORANGE)
    with p.when((27.0, p.end), still=False):
        for k in range(4):
            p.rect(20 + 384 * (k % 2), 44 + 157 * (k // 2), 376, 151, "none", ORANGE, 8, 3)
    p.steps("e4-one-key", [
        (5.2, 4.8, "Paxos: one leader, one round trip", "Paxos: every write goes to the leader and commits "
         "after one round trip to a majority."),
        (11.0, 10.4, "EPaxos: no leader, one round trip", "EPaxos: every node takes writes; with different "
         "keys, one round trip is enough."),
        (16.0, 15.6, "One key, Paxos: nothing changes", "Two writes to one key change nothing for Paxos: "
         "its leader orders all writes anyway."),
        (21.4, 21.0, "One key, EPaxos: the answer differs", "In EPaxos, node 2 already knows a write to the "
         "same key, so its answer differs."),
        (26.4, 25.6, "EPaxos can need a second round trip", "Node 1 must ask again, so this write commits only "
         "after a second round trip."),
        (32, 30.6, "Compared: the latency of all four cells", "All four cells run at one rate, 75 % of the "
         "smaller r_max; within a system, only the share of one key changes."),
    ])
    p.save(path)


def record(p, kill, back, xk, xb, x1=780):
    """The time line under the E5 pictures of etcd and Paxos: planned writes, and
    the one-second intervals with a commit. back = None: no commit returns."""
    x0, s = 150, 21                                      # one second is 21 px
    p.text(20, 272, "writes planned", 14)
    p.text(20, 296, "commits in", 14)
    p.text(20, 313, "each second", 14)
    n = int((x1 - x0) // s)
    for k in range(n * 2):
        p.line(x0 + 5 + k * s / 2, 261, x0 + 5 + k * s / 2, 273, INK, 2)
    empty = []
    for k in range(n):
        x = x0 + k * s
        dead = x > xk and (back is None or x + s <= xb)
        if dead:
            empty.append(x)
        if dead and back and x > xk + 2 * s and x + 3 * s <= xb:
            continue                                     # how many: a result, not known yet
        if dead:
            p.rect(x + 1, 287, s - 3, 20, "#fff", RED, 3, 1.4, 'stroke-dasharray="3 2"')
        else:
            p.rect(x + 1, 287, s - 3, 20, GREEN, GREEN, 3)
            p.add(f'<path d="M{x + 5} 297l3.2 3.6l6-7" fill="none" stroke="#fff" stroke-width="2"/>')
    if back:
        p.text((xk + xb) / 2, 302, "how many?", 14, RED, True, "middle")
    # what has not happened yet is covered
    head = [(0, x0 + 40), (kill, xk)] + ([(back, xb)] if back else []) + [(p.end - 2.2, x1 + 3)]
    f = [(t, f"transform:translate({x}px,0);opacity:1") for t, x in head]
    f += [(p.end, f"transform:translate({x1 + 3}px,0);opacity:1"),
          (p.end + .2, f"transform:translate({x1 + 3}px,0);opacity:0"),
          (p.T, f"transform:translate({x0 + 40}px,0);opacity:1")]
    p.add(f'<g clip-path="url(#tl)"><g opacity="0" {p.anim(f)}><rect x="0" y="256" width="640" height="54" '
          f'fill="#fff"/><line y1="254" y2="312" stroke="{BLUE}" stroke-width="3"/></g></g>')
    p.add(f'<clipPath id="tl"><rect x="{x0 - 4}" y="250" width="{x1 - x0 + 8}" height="66"/></clipPath>')
    p.line(xk, 238, xk, 352, RED, 2)
    p.line(192, 238, 192, 312, GREY, 1.4, 'stroke-dasharray="4 3"')
    p.text(197, 250, "60 s: count starts", 14, GREY)
    p.text(xk + 6, 250, "120 s: kill", 14, RED, True)
    p.text(780, 250, "240 s: end", 14, GREY, anchor="end")
    p.text(20, 346, "a drawing, not to scale", 14, GREY)
    return empty[0] + 1, empty[-1] + s - 1


def span(p, x0, x1, y, s, color, t, right=""):
    """A measured length with its name."""
    with p.when((t, p.end)):
        p.line(x0, y, x1, y, color, 2.4)
        p.line(x0, y - 6, x0, y + 6, color, 2.4)
        p.line(x1, y - 6, x1, y + 6, color, 2.4)
        if s:
            w = 7.6 * len(s) + 8
            p.rect(round((x0 + x1 - w) / 2, 1), y - 9, round(w, 1), 18, "#fff", "none", 0, 0)
            p.text((x0 + x1) / 2, y + 5, s, 14, color, True, "middle")
        if right:
            p.text(x1 + 10, y + 5, right, 14)


def e5_etcd(path):
    T, KILL, LEAD, BACK = 31, 6.4, 16.6, 20.2
    p = Exp(T, "E5, etcd: how long do writes stop?", "3 nodes, 50 % of r_max, 30 trials",
            "The leader of three etcd nodes is killed 120 seconds after the start. The other two hear "
            "nothing, one asks for votes and becomes the leader, and writes commit again. Failover time is "
            "the time from the kill to the first commit. The longest gap counts whole seconds without a commit.")
    N = [(250, 62), (250, 170), (470, 116)]
    p.client(20, 112)
    R, L3 = 374, 470
    # normal operation: a write enters at the leader
    def write(t, i, c, others, until):
        """client -> node i (leader) -> others -> back"""
        x, y = N[i]
        p.msg(t, t + .8, *c, until=until, still=i == 0)
        for a, b in others:
            p.msg(t + 1.0, t + 1.9, a, b, until=until, still=i == 0)
            p.msg(t + 2.2, t + 3.0, (b[0] + (10 if a[0] == b[0] else 0), b[1] + (0 if a[0] == b[0] else 12)),
                  (a[0] + (10 if a[0] == b[0] else 0), a[1] + (0 if a[0] == b[0] else 12)), GREEN, until=until)
        d = 14
        p.msg(t + 3.2, t + 4.0, (c[1][0], c[1][1] + d), (c[0][0], c[0][1] + d), GREEN, until=until)
    c1, c2 = ((133, 124), (249, 88)), ((133, 150), (249, 190))
    write(.8, 0, c1, [((300, 119), (300, 157)), ((R + 1, 90), (L3 - 1, 126))], 6.2)
    # kill
    p.msg(KILL - .1, KILL + .8, (133, 124), (249, 88), RED, until=10.0, w=3, r=8)
    # silence: a planned write reaches a follower and does not commit
    p.msg(10.4, 11.3, *c2, GREY, until=16.2)
    p.msg(11.5, 12.4, (133, 140), (469, 140), GREY, until=16.2)
    with p.when((12.0, 16.2), still=False):
        p.text(310, 135, "not committed", 14, RED, True, "middle")
    # the vote
    p.msg(13.4, 14.4, (R + 1, 190), (L3 - 1, 158), ORANGE, until=16.4, w=3)
    p.msg(14.8, 15.8, (L3 - 1, 171), (R + 1, 203), ORANGE, until=16.4, w=3)
    with p.when((13.4, 16.4), still=False):
        p.text(424, 218, "vote?  yes", 14, ORANGE, True, "middle")
    write(LEAD, 1, c2, [((R + 1, 190), (L3 - 1, 158))], 21.4)
    p.machine(*N[0], "node 1", "log on disk", [("leader", "lead", (0, KILL + .8), True),
                                            ("killed", "dead", (KILL + 1.0, p.end), False)], dead=KILL + .8)
    p.machine(*N[1], "node 2", "log on disk", [("follower", "plain", (0, 12.8), True),
                                            ("candidate", "asks", (13.0, 16.2), False),
                                            ("new leader", "lead", (16.4, p.end), False)])
    p.machine(*N[2], "node 3", "log on disk", [("follower", "plain", (0, p.T), True)])
    p.check(R - 2, 62, 3.9, 6.2)
    p.check(R - 2, 170, LEAD + 3.1, p.end, still=False)
    p.text(630, 84, "the leader is killed,", 14)
    p.text(630, 103, "whichever node it is", 14)
    p.text(630, 140, "2 of 3 nodes remain:", 14)
    p.text(630, 159, "a majority, so they", 14)
    p.text(630, 178, "can elect and commit", 14)
    xk, xb = 330, 557
    e0, e1 = record(p, KILL + .8, BACK, xk, xb)
    span(p, xk, xb, 326, "failover time", INK, BACK + .8, "from the kill to the first commit")
    span(p, e0, e1, 347, "longest gap", RED, 25.2, "full seconds without a commit")
    p.steps("e5-etcd", [
        (6.2, 5.4, "Normal: the leader copies and commits", "In normal operation the leader copies each "
         "write, and 2 of 3 on disk is a commit."),
        (10.2, 9.4, "At 120 s: the leader is killed", "At 120 seconds the harness kills the leader, "
         "whichever node it is."),
        (12.8, 12.6, "No commits; the client still sends", "Nothing commits, but the client still sends "
         "every write at its planned time."),
        (16.4, 16.1, "Node 2 asks for votes and wins", "Node 2 hears no leader, asks for votes, and has 2 "
         "of 3 with its own."),
        (25.0, 21.2, "Writes commit: failover time ends", "The new leader commits again: the failover time "
         "ends at the first commit."),
        (31, 27.6, "Longest gap: full seconds, no commit", "The longest gap counts full seconds without a "
         "commit; its real length is a result."),
    ])
    p.save(path)


def e5_paxos(path):
    T, KILL = 31, 11.0
    p = Exp(T, "E5, Paxos: what does Paxi do without its leader?", "3 nodes, 12.5 % of r_max, 3 trials",
            "The client sends every write to node 2, which forwards it to node 1, the leader. The leader is "
            "killed 120 seconds after the start. Node 2 goes on forwarding to the dead leader, Paxi elects "
            "no other one, and no write commits until the end of the run.")
    N = {2: (222, 116), 1: (452, 62), 3: (452, 170)}
    p.client(20, 112)
    r2, l = 347, 451
    fwd, bwd = ((r2, 128), (l, 82)), ((l, 98), (r2, 144))
    # one write
    p.msg(.8, 1.7, (133, 136), (221, 136), until=5.2, still=True)
    p.msg(2.1, 3.2, *fwd, until=5.2, still=True)
    p.msg(5.6, 6.5, *bwd, until=7.0)
    p.msg(5.6, 6.5, (500, 119), (500, 157), until=10.6, still=True)
    p.msg(6.8, 7.7, (522, 169), (522, 119), GREEN, until=10.6)
    p.msg(7.2, 8.0, *fwd, GREEN, until=8.6)
    p.msg(8.6, 9.3, *bwd, GREEN, until=10.6)
    p.msg(9.4, 10.1, (221, 156), (133, 156), GREEN, until=10.6, still=True)
    # kill
    p.msg(KILL - .1, KILL + .8, (133, 122), (l, 72), RED, until=14.4, w=3, r=8)
    # writes go to a dead leader
    for t in (14.8, 16.6):
        p.msg(t, t + .7, (133, 136), (221, 136), GREY, until=t + 1.6 if t < 16 else p.end)
        p.msg(t + .8, t + 1.6, *fwd, GREY, until=t + 1.7 if t < 16 else p.end)
    with p.when((18.2, p.end), still=False):
        p.text(396, 146, "no answer", 14, RED, True, "middle")
    p.machine(*N[2], "node 2", "log in memory", [("follower", "plain", (0, p.T), True)])
    p.machine(*N[1], "node 1", "log in memory", [("leader", "lead", (0, KILL + .8), True),
                                            ("killed", "dead", (KILL + 1.0, p.end), False)], dead=KILL + .8)
    p.machine(*N[3], "node 3", "log in memory", [("follower", "plain", (0, p.T), True)])
    p.check(574, 62, 8.1, 10.6)
    p.text(610, 84, "node 2 is the entry", 14)
    p.text(610, 103, "of every write", 14)
    with p.when((20.6, p.end)):
        p.text(610, 136, "nodes 2 and 3 are still", 14)
        p.text(610, 155, "a majority, but Paxi", 14)
        p.text(610, 174, "starts no election", 14, RED, True)
        p.text(610, 200, "a property of Paxi,", 14)
        p.text(610, 219, "not of Paxos", 14)
    with p.when((20.6, 24.4), still=False):
        p.add(f'<path d="M222 {116 + 56 + 8}h124" stroke="{ORANGE}" stroke-width="4"/>'
              f'<path d="M452 {170 + 56 + 6}h124" stroke="{ORANGE}" stroke-width="4"/>')
    xk = 330
    e0, e1 = record(p, KILL + .8, None, xk, None)
    span(p, e0, e1, 330, "no commit until the end of the run", RED, 26.0)
    p.steps("e5-paxos", [
        (5.4, 4.8, "Node 2 takes the write, node 1 leads", "The client sends every write to node 2, which "
         "forwards it to node 1, the leader."),
        (10.8, 10.4, "2 of 3 have it in memory: committed", "The write commits when 2 of 3 nodes have it in "
         "memory; the answer goes back through node 2."),
        (14.6, 13.8, "At 120 s: the leader is killed", "At 120 seconds the harness kills node 1, the "
         "leader."),
        (20.4, 19.4, "Node 2 forwards to a dead node", "Node 2 still forwards every write to node 1; after "
         "5 seconds without an answer the client gives up."),
        (25.6, 24.0, "Paxi elects no new leader", "Two of three nodes are alive, but Paxi has no failure "
         "detector and elects no new leader."),
        (31, 28.0, "Expected: no commit until the end", "Expected: no write commits until the end of the run, "
         "a property of Paxi and not of Paxos."),
    ])
    p.save(path)


def e5_cometbft(path):
    T, KILL = 35, 11.6
    p = Exp(T, "E5, CometBFT: one of four is killed", "4 nodes, 50 % of r_max, 30 trials",
            "Four validators take turns to propose a block, and each block needs three of four votes, twice. "
            "One validator is killed 120 seconds after the start. Three of four still agree, so heights go "
            "on. Each time the turn of the killed validator comes, the others wait for a timeout and the "
            "next one proposes.")
    N = [(172, 62), (366, 62), (366, 170), (172, 170)]
    W, H = 104, 50
    C = [(x + W / 2, y + H / 2) for x, y in N]
    p.client(20, 112, 100)
    p.text(20, 196, "writes go to all", 14)
    p.text(20, 214, "nodes in turn", 14)
    for i in range(4):
        for j in range(i):
            p.line(*C[i], *C[j], "#d0d7de", 1.6)

    # who proposes: (start, end, node), and the votes that follow
    def edge(i, j, pill=0):
        (ax, ay), (bx, by) = C[i], C[j]
        if ay == by:
            s = 1 if bx > ax else -1
            return (ax + s * (W / 2 + 1), ay), (bx - s * (W / 2 + 1), by)
        if ax == bx:
            s = 1 if by > ay else -1
            return (ax, ay + s * (H / 2 + (1 if s > 0 else 1 + pill))), (bx, by - s * (H / 2 + 1))
        s, u = (1 if bx > ax else -1), (1 if by > ay else -1)
        return (ax + s * (W / 2 + 1), ay + u * 19), (bx - s * (W / 2 + 1), by - u * 19)

    def propose(t, i, alive, until, still=False, d=.8):
        for j in alive:
            if j != i:
                p.msg(t, t + d, *edge(i, j, 12), until=until, still=still)

    def votes(t, alive, nil=False):
        with p.when((t, t + .9), still=False):
            for i in alive:
                for j in alive:
                    if j < i:
                        a, b = edge(i, j)
                        p.line(*a, *b, ORANGE, 3, 'stroke-dasharray="4 4"' if nil else "")
    ALL, REST = [0, 1, 2, 3], [0, 1, 3]
    turns = []                                           # (start, end, node)
    propose(.8, 0, ALL, 2.0, still=True)
    votes(2.4, ALL)
    votes(4.0, ALL)
    turns.append((0, 6.0, 0))
    for k in (1, 2, 3):
        t = 6.2 + (k - 1) * 1.4
        turns.append((t, t + 1.2, k))
        propose(t + .1, k, ALL, t + 1.1, d=.5)
    p.msg(KILL - .5, KILL + .4, (121, 138), (365, 178), RED, until=14.6, w=3, r=8)
    turns.append((10.6, 16.6, 0))
    turns.append((16.8, 18.4, 1))
    propose(14.9, 0, REST, 16.4, d=.5)
    votes(15.5, REST)
    propose(17.0, 1, REST, 18.2, d=.5)
    turns.append((22.4, 25.0, 3))
    propose(22.8, 3, REST, 24.8, d=.7)
    turns += [(25.4, 26.6, 3), (26.8, 27.8, 0), (28.0, 29.0, 1), (31.2, p.end, 3)]
    # nodes
    for i, (x, y) in enumerate(N):
        p.rect(x, y, W, H, "#fff", INK, sw=1.4)
        if i == 2:
            with p.when((KILL + .4, p.end), still=False):
                p.rect(x, y, W, H, "#fbe9e9", RED, sw=2)
        p.text(x + W / 2, y + 33, f"node {i + 1}", 15, bold=True, anchor="middle")
        mine = [(a, b) for a, b, k in turns if k == i]
        with p.when(*mine, still=i == 0):
            p.pill(x + W / 2, y, "proposes")
        if i == 2:
            with p.when((KILL + .6, 18.6), (22.6, 29.0), (31.2, p.end), still=False):
                p.pill(x + W / 2, y, "killed", RED)
            with p.when((18.8, 22.4), (29.2, 31.0), still=False):
                p.pill(x + W / 2, y, "its turn: silent", RED)
    # the two votes of the height
    p.text(506, 74, "votes for this height", 14, bold=True)
    for r, (name, t0) in enumerate([("prevote", 2.9), ("precommit", 4.5)]):
        y = 92 + 34 * r
        p.text(506, y + 17, name, 14)
        for i in range(4):
            x = 580 + 32 * i
            p.rect(x, y, 26, 24, "#fff", LINE, 4)
            p.text(x + 13, y + 17, i + 1, 14, GREY, anchor="middle")
            # voted for the block
            on = [(t0, 6.0)] + ([(15.9 + .4 * r, 18.4)] if i != 2 else [])
            on += [(23.7 + .5 * r, 29.0), (31.5 + .3 * r, p.end)] if i != 2 else []
            with p.when(*on):
                p.rect(x, y, 26, 24, GREEN, GREEN, 4)
                p.text(x + 13, y + 17, i + 1, 14, "#fff", True, "middle")
            if i != 2:                                   # voted for nothing (nil)
                with p.when((20.4 + .5 * r, 22.4), (30.0 + .3 * r, 31.0), still=False):
                    p.rect(x, y, 26, 24, "#fdefe6", ORANGE, 4, 2, 'stroke-dasharray="4 2"')
                    p.text(x + 13, y + 17, "nil", 14, ORANGE, anchor="middle")
            else:
                with p.when((KILL + .6, p.end), still=False):
                    p.cross(x + 13, y + 12, 9)
        with p.when((t0 + .4, 6.0), (16.2 + .4 * r, 18.4), (24.0 + .5 * r, 29.0), (31.7 + .3 * r, p.end)):
            p.text(714, y + 17, "enough", 14, GREEN, True)
    with p.when((18.8, 22.4), (29.2, 31.0), still=False):
        p.text(506, 184, "the others wait (timeout_propose),", 14, RED, True)
        p.text(506, 203, "vote nil, and wait once more", 14, RED, True)
    with p.when((0, 18.6), (22.6, 29.0), (31.2, p.end)):
        p.text(506, 184, "a block needs 3 of 4, twice", 14)
        p.text(506, 203, "timeouts as in the CometBFT defaults", 14, GREY)
    # the chain: one box per height, with its first proposer
    p.text(20, 272, "heights, with", 14)
    p.text(20, 290, "the proposer", 14)
    x, y, w, wt = 122, 259, 41, 92
    kinds = [1, 2, 3, 4, 1, 2, "3", 4, 1, 2, "3"]
    done = [6.0, 7.4, 8.8, 10.2, 16.4, 18.4, 25.0, 26.6, 27.8, 29.0, 32.2]
    gaps, heads = [], [(0, x)]
    for k, (kind, t) in enumerate(zip(kinds, done)):
        if isinstance(kind, str):
            p.rect(x, y, wt, 34, "#fbe9e9", RED, 4, 1.4, 'stroke-dasharray="4 3"')
            p.text(x + wt / 2, y + 22, "3: timeout", 14, RED, True, "middle")
            gaps.append((x, x + wt + w))
            heads += [(18.8, x), (22.4, x + wt)] if k == 6 else [(29.2, x), (31.0, x + wt)]
            x += wt
            kind = 4
        p.rect(x, y, w - 3, 34, "#e3f3ee", GREEN, 4)
        p.text(x + 13, y + 22, kind, 14, bold=True, anchor="middle")
        p.add(f'<path d="M{x + 22} {y + 17}l3.4 4l6.4-8" fill="none" stroke="{GREEN}" stroke-width="2.4"/>')
        if k == 4:
            xk = x + 4
            heads.append((KILL + .4, xk))
        x += w
        heads.append((t, x))
    x1 = x
    f = [(t, f"transform:translate({v}px,0);opacity:1") for t, v in heads]
    f += [(p.end, f"transform:translate({x1}px,0);opacity:1"),
          (p.end + .2, f"transform:translate({x1}px,0);opacity:0"), (T, "transform:translate(122px,0);opacity:1")]
    p.add(f'<g clip-path="url(#tl)"><g opacity="0" {p.anim(f)}><rect x="0" y="254" width="680" height="44" '
          f'fill="#fff"/><line y1="252" y2="300" stroke="{BLUE}" stroke-width="3"/></g></g>')
    p.add('<clipPath id="tl"><rect x="118" y="250" width="666" height="54"/></clipPath>')
    p.line(xk, 238, xk, 338, RED, 2)
    p.text(xk + 6, 250, "120 s: kill", 14, RED, True)
    p.text(780, 250, "240 s: end", 14, GREY, anchor="end")
    span(p, xk, 122 + 5 * w - 4, 316, "", INK, 16.8)
    with p.when((16.8, p.end)):
        p.text(xk - 8, 321, "failover time", 14, bold=True, anchor="end")
    for (a, b), t in zip(gaps, (25.4, 32.4)):
        span(p, a, b - 4, 316, "gap", RED, t)
    p.text(20, 346, "a drawing, not to scale", 14, GREY)
    with p.when((25.4, p.end)):
        p.text(780, 346, "every gap is recorded", 14, anchor="end")
    p.steps("e5-cometbft", [
        (6.1, 5.6, "One node proposes; 3 of 4 votes, twice", "One node proposes a block, and it needs 3 of "
         "4 votes, twice."),
        (10.4, 9.8, "The next height has the next proposer", "Each new height has the next node as its "
         "proposer."),
        (14.7, 13.8, "At 120 s: one node is killed", "At 120 seconds one node is killed, here node 3; the "
         "choice rotates over the trials."),
        (18.6, 18.2, "3 of 4 are enough: heights go on", "The other three are enough for both votes, so new "
         "heights still commit."),
        (25.2, 24.8, "Its turn: a timeout, then the next one", "When it is the turn of node 3, the others "
         "wait for a timeout, and then node 4 proposes."),
        (35, 33.4, "Again at every fourth height", "This comes back at every fourth height, and every gap "
         "is recorded."),
    ])
    p.save(path)

out = Path(sys.argv[1])
experiment(out / "experiment.svg")
topology(out / "topology.svg")
systems(out / "systems.svg")
latency(out / "latency.svg")
exp = out / "experiments"
exp.mkdir(exist_ok=True)
e1_load(exp / "e1-load.svg")
e2_disk_routing(exp / "e2-disk-routing.svg")
e3_cluster_size(exp / "e3-cluster-size.svg")
e4_one_key(exp / "e4-one-key.svg")
e5_etcd(exp / "e5-etcd.svg")
e5_cometbft(exp / "e5-cometbft.svg")
e5_paxos(exp / "e5-paxos.svg")
(exp / "steps.json").write_text(json.dumps(STEPS, indent=1) + "\n")
