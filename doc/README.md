# NL2KIF Developer's Manual (LaTeX)

Build with `make`, or `pdflatex main && pdflatex main`. Needs a TeX Live (or MiKTeX) with
`tikz`, `fvextra`, `longtable`, `booktabs`, `newunicodechar`, `framed` and `xurl`.
`main.pdf` is the built manual.

| Path | Contents |
|---|---|
| `main.tex` | The document: title, contents, list of figures, the sections, Appendix A |
| `preamble.tex` | Packages, code-highlighting colours, Unicode characters |
| `sections/01-overview.tex` ... `09-extending.tex` | Sections 1-9 |
| `sections/10-appendix-rust.tex` | Appendix A: the Rust implementation |
| `figures/*.mmd`, `figures/*.pdf` | UML class and state diagrams: Mermaid sources and their PDFs |
| `figures/timing-*.tex`, `figures/timing-lanes.tex` | UML timing diagrams in TikZ, and their macros |
| `render-figures.sh` | Re-renders the Mermaid PDFs (`make figures`; needs `mmdc` from @mermaid-js/mermaid-cli) |
