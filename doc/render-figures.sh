#!/usr/bin/env bash
# render-figures.sh: render the Mermaid diagram sources (figures/*.mmd) to PDF figures.
# Needs the Mermaid CLI: npm install -g @mermaid-js/mermaid-cli (provides mmdc).
# The PDFs are included in the download, so this is only needed after editing a .mmd file.
set -euo pipefail
cd "$(dirname "$0")/figures"
command -v mmdc >/dev/null || { echo "mmdc not found: npm install -g @mermaid-js/mermaid-cli" >&2; exit 1; }
for source in *.mmd; do
  echo "rendering $source"
  mmdc -q -c mermaid-config.json --pdfFit -i "$source" -o "${source%.mmd}.pdf"
done
