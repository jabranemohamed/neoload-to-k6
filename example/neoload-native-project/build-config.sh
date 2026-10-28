#!/usr/bin/env bash
# Rebuilds K6_Demo/config.zip from the readable XML sources in config-src/.
# NeoLoad stores its project as a ZIP of three files (repository.xml, scenario.xml, settings.xml).
set -euo pipefail
cd "$(dirname "$0")"
rm -f K6_Demo/config.zip
zip -j -X -q K6_Demo/config.zip config-src/repository.xml config-src/scenario.xml config-src/settings.xml
unzip -l K6_Demo/config.zip
