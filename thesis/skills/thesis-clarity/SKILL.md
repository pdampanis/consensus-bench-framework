---
name: thesis-clarity
description: Rewrites or drafts undergraduate Diploma Thesis sections in clear, natural, novice-friendly academic English without AI fluff, robotic staccato, or internal audit leakage, ending with a whiteboard oral-defense check.
---

# Undergraduate Thesis Clarity & Pedagogy Skill

Target reader: a smart final-year CS undergraduate and a university examination committee (not a formal-methods PhD reviewer).

## 1. Pedagogical Order (Intuition -> Example -> Formalism)
For every concept (e.g., FLP, quorums, linearizability, Raft terms, Tendermint locking):
1. Start with the **plain-English problem** (1–2 sentences: what breaks in real life if we don't solve this?).
2. Walk through a **concrete mini-example** (3 nodes, `PUT(x=5)` vs `PUT(x=7)`).
3. Only THEN state the formal definition, equation, or bound.
4. Close with 1 sentence linking the concept to **Chapters 3–6 of this thesis**.

## 2. Anti-Slop & Natural Human Academic Style
- **Ban AI marketing fluff:** Never use "delve", "tapestry", "paradigm shift", "crucial landscape", "testament to", "robust framework", or empty throat-clearing.
- **Ban robotic staccato:** Vary sentence length naturally (12–24 words average). Connect cause and effect with clear transitions ("because", "as a result", "however") instead of stacking 8-word declarative fragments.
- **Ban meta-audit leakage:** NEVER mention "the corpus", "paywalls", "Crossref checks", "not read independently", or "nothing is quoted verbatim" inside thesis prose or captions. Either cite a paper you read, or cite a secondary survey cleanly ("as surveyed by Amiri et al. [38]").
- **Ban conversational "you" and ALL-CAPS emphasis:** Use crisp third-person ("a cluster", "a replica", "an operator") and `\emph{...}` for emphasis.
- **One unified notation:** Always use $n$ (total nodes) and $f$ (max tolerated faults) in thesis prose and equations; footnote legacy $N/t$ notation once in Chapter 2.

## 3. Undergraduate Scope Guard (No Oral-Defense Landmines)
- Flag and offer to cut any advanced theorem or bound (e.g., $4f+1$ order-fairness, $5f\pm 1$ FaB, adaptive adversaries) that is NOT directly needed to understand Chapters 3–6.

## 4. Mandatory Author Mastery Check (Output After Every Subsection)
Before suggesting a commit, output:
1. **30-Second Whiteboard Explanation:** How the author can explain this subsection aloud without notes.
2. **2 Likely Committee Questions** targeting this exact subsection + crisp 2-sentence answers.
