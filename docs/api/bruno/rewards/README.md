# Bruno collection: rewards-service

Open this folder in [Bruno](https://www.usebruno.com/) and select the `local` environment.

1. Run **01 Register** once (a 409 means the user already exists, which is fine), then **02 Login**. Login stores `accessToken` and `refreshToken`.
2. The wallet, lots, statement and transactions requests use `accessToken`.
3. The internal requests need a service token. Run `scripts/service-token.sh` from the repo root (it needs `make keys`) and paste the output into the `serviceToken` secret. The token is valid for 5 minutes.
4. Every internal POST sends a fresh `Idempotency-Key`. To see a replay, copy a key from one request into the next.

`scripts/demo-rewards.sh` runs the same flow with curl and checks its output. These files were written by hand against `docs/api/rewards.md`. Bruno was not installed on the build machine, so the collection has not been run in Bruno itself.
