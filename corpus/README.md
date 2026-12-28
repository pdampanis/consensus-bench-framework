# corpus/

The source papers of the thesis. The PDF files are not in this repository, because their publishers hold
the rights. The list below gives the link of each paper. `MANIFEST.tsv` has the checksum of the exact file
that was read. `thesis/bib/references.bib` marks a source `VERIFIED-PDF` when its statements were checked
against that file.

## Papers

25 papers. Some were read in two copies, so `MANIFEST.tsv` has 41 files.

| Year | Authors | Title | Link |
|---|---|---|---|
| 1978 | Lamport | Time, Clocks, and the Ordering of Events in a Distributed System | <https://doi.org/10.1145/359545.359563> |
| 1985 | Fischer et al. | Impossibility of Distributed Consensus with One Faulty Process | <https://doi.org/10.1145/3149.214121> |
| 1998 | Lamport | The Part-Time Parliament | <https://doi.org/10.1145/279227.279229> |
| 2001 | Lamport | Paxos Made Simple | <https://lamport.azurewebsites.net/pubs/paxos-simple.pdf> |
| 2013 | Moraru et al. | There Is More Consensus in Egalitarian Parliaments | <https://doi.org/10.1145/2517349.2517350> |
| 2014 | Ongaro and Ousterhout | In Search of an Understandable Consensus Algorithm | <https://www.usenix.org/conference/atc14/technical-sessions/presentation/ongaro> |
| 2015 | Howard et al. | Raft Refloated: Do We Have Consensus? | <https://doi.org/10.1145/2723872.2723876> |
| 2016 | Buchman | Tendermint: Byzantine Fault Tolerance in the Age of Blockchains | <https://hdl.handle.net/10214/9769> |
| 2018 | Buchman et al. | The Latest Gossip on BFT Consensus | <https://arxiv.org/abs/1807.04938> |
| 2019 | Ailijiang et al. | Dissecting the Performance of Strongly-Consistent Replication Protocols | <https://doi.org/10.1145/3299869.3319893> |
| 2019 | Arun et al. | Speeding up Consensus by Chasing Fast Decisions | <https://arxiv.org/abs/1704.03319> |
| 2019 | Yin et al. | HotStuff: BFT Consensus in the Lens of Blockchain | <https://arxiv.org/abs/1803.05069> |
| 2019 | Yin et al. | HotStuff: BFT Consensus with Linearity and Responsiveness | <https://doi.org/10.1145/3293611.3331591> |
| 2020 | Howard and Mortier | Paxos vs Raft: Have We Reached Consensus on Distributed Consensus? | <https://doi.org/10.1145/3380787.3393681> |
| 2021 | Alqahtani and Demirbas | Bottlenecks in Blockchain Consensus Protocols | <https://doi.org/10.1109/COINS51742.2021.9524210> |
| 2021 | Cason et al. | The Design, Architecture and Performance of the Tendermint Blockchain Network | <https://doi.org/10.1109/SRDS53918.2021.00012> |
| 2021 | Matte et al. | Scalable but Wasteful: Current State of Replication in the Cloud | <https://doi.org/10.1145/3465332.3470882> |
| 2021 | Sondhi | Empirical Performance Evaluation of Consensus Algorithms in Permissioned Blockchain Platforms | University of Windsor, library of theses |
| 2021 | Tollman et al. | EPaxos Revisited | <https://www.usenix.org/conference/nsdi21/presentation/tollman> |
| 2022 | Buchman et al. | Revisiting Tendermint: Design Tradeoffs, Accountability, and Practical Use | <https://doi.org/10.1109/DSN-S54099.2022.00014> |
| 2023 | Berger et al. | Scalable Performance Evaluation of Byzantine Fault-Tolerant Systems Using Network Simulation | <https://doi.org/10.1109/PRDC59308.2023.00030> |
| 2023 | Malkhi and Nayak | Extended Abstract: HotStuff-2: Optimal Two-Phase Responsive BFT | <https://eprint.iacr.org/2023/397> |
| 2024 | Amiri et al. | The Bedrock of Byzantine Fault Tolerance: A Unified Platform for BFT Protocols Analysis, Implementation, and Experimentation | <https://www.usenix.org/conference/nsdi24/presentation/amiri> |
| 2024 | Jalalzai et al. | Fast-HotStuff: A Fast and Robust BFT Protocol for Blockchains | <https://doi.org/10.1109/TDSC.2023.3308848> |
| 2024 | Zhang et al. | Reaching Consensus in the Byzantine Empire: A Comprehensive Review of BFT Consensus Algorithms | <https://doi.org/10.1145/3636553> |

## Steps
Run from the repository root.
1. Check the files against the list and the bibliography:
   `python3 scripts/corpus.py verify`. The last line says `0 problem(s)`. `WARN` lines can stay, also the one
   that counts the papers that you do not have.
2. See which sources are not here: `python3 scripts/corpus.py fetch --dry-run`.
   Without `--dry-run` it downloads the open-access ones (arXiv, IACR) only.
3. After you add or replace a PDF: `python3 scripts/corpus.py manifest` (needs `pdftotext`),
   then fill the `bibkey` column of `MANIFEST.tsv` and run step 1.

## Files
| File | What it is |
|---|---|
| `*.pdf` | the papers, only on your own disk (`.gitignore`) |
| `MANIFEST.tsv` | per file: checksum, size, identifier, title and bibliography key |
