# Build the NL2KIF Developer's Manual: make (pdfLaTeX, twice for the contents and figure list)
main.pdf: main.tex preamble.tex sections/*.tex figures/*.tex figures/*.pdf
	pdflatex -interaction=nonstopmode -halt-on-error main.tex
	pdflatex -interaction=nonstopmode -halt-on-error main.tex

figures: ## re-render the Mermaid diagrams after editing figures/*.mmd (needs mmdc)
	./render-figures.sh

clean:
	rm -f main.aux main.log main.out main.toc main.lof

.PHONY: figures clean
