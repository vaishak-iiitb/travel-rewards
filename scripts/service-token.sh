#!/usr/bin/env bash
# Prints a short-lived service token, minted as booking-service would mint it: RS256 over the
# service key in $AUTH_KEYS_DIR (default ops/keys, from `make keys`), scope rewards:reserve, 5 min.
# For local demos and the Bruno collection only. The key pair is generated locally and never committed.
set -euo pipefail
KEYS_DIR=${AUTH_KEYS_DIR:-ops/keys}
SCOPE=${SCOPE:-rewards:reserve}
[ -f "$KEYS_DIR/service-jwt-private.pem" ] || { echo "no keys in $KEYS_DIR: run make keys" >&2; exit 1; }
b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }
now=$(date +%s)
header=$(printf '{"alg":"RS256","typ":"JWT"}' | b64url)
payload=$(jq -cn --argjson now "$now" --arg jti "$(uuidgen | tr 'A-Z' 'a-z')" --arg scope "$SCOPE" \
  '{iss:"booking-service",sub:"booking-service",aud:["rewards-service"],scope:$scope,iat:$now,exp:($now+300),jti:$jti}' | b64url)
sig=$(printf '%s.%s' "$header" "$payload" | openssl dgst -sha256 -sign "$KEYS_DIR/service-jwt-private.pem" -binary | b64url)
printf '%s.%s.%s\n' "$header" "$payload" "$sig"
