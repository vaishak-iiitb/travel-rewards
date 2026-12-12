#!/usr/bin/env bash
# Generates local RS256 key pairs for development (ADR-21). Never commit them:
# ops/keys/ and *.pem are gitignored.
#   user-jwt-*     rewards-service signs user access tokens; every service verifies them
#   service-jwt-*  booking-service signs service tokens; rewards-service verifies them
set -euo pipefail
dir="${1:-ops/keys}"
mkdir -p "$dir"
chmod 700 "$dir"
for name in user-jwt service-jwt; do
  if [[ -f "$dir/$name-private.pem" ]]; then
    echo "exists: $dir/$name-private.pem (delete it to regenerate)"
    continue
  fi
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$dir/$name-private.pem" 2>/dev/null
  openssl pkey -in "$dir/$name-private.pem" -pubout -out "$dir/$name-public.pem"
  chmod 600 "$dir/$name-private.pem"
  echo "created: $dir/$name-private.pem, $dir/$name-public.pem"
done
