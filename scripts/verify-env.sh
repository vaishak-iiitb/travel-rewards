#!/usr/bin/env bash
ok=1
chk() { if "${@:2}" >/dev/null 2>&1; then echo "OK   $1"; else echo "FAIL $1"; ok=0; fi; }
chk "java 21"        bash -c 'java -version 2>&1 | grep -q "\"21"'
chk "maven"          mvn -v
chk "docker daemon"  docker info
chk "docker compose" docker compose version
chk "git"            git --version
chk "make"           make -v
chk "k6"             k6 version
[ $ok -eq 1 ] && echo "All good." || { echo "Fix the FAIL lines above."; exit 1; }
