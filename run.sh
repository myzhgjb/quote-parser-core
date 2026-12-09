#!/usr/bin/env bash
cd "$(dirname "$0")" || exit 1
[ -f .env ] && set -a && . ./.env && set +a
if [ ! -f target/quote-parser-1.0.0.jar ]; then
  mvn -q -DskipTests package || exit 1
fi
java -jar target/quote-parser-1.0.0.jar
