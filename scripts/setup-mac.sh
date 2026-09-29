#!/usr/bin/env bash
# Session 0: install everything needed on macOS (Apple Silicon or Intel). Safe to re-run.
set -euo pipefail

say() { printf "\n\033[1;34m==> %s\033[0m\n" "$*"; }

say "Xcode command line tools (gives you git + make)"
if ! xcode-select -p >/dev/null 2>&1; then
  xcode-select --install || true
  echo "Finish the Xcode CLT installer popup, then re-run this script."; exit 1
fi

say "Homebrew"
if ! command -v brew >/dev/null 2>&1; then
  /bin/bash -c "$(curl -fsSL https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh)"
fi
if [ -x /opt/homebrew/bin/brew ]; then eval "$(/opt/homebrew/bin/brew shellenv)"; fi
if [ -x /usr/local/bin/brew ]; then eval "$(/usr/local/bin/brew shellenv)"; fi

say "JDK 21, Maven, k6, jq, git"
brew install openjdk@21 maven k6 jq git

say "Docker Desktop"
if ! command -v docker >/dev/null 2>&1 && [ ! -d /Applications/Docker.app ]; then
  brew install --cask docker
fi
echo "Open Docker Desktop once (Applications > Docker) and wait until the whale icon says 'running'."

say "Shell config (~/.zshrc)"
ZRC="$HOME/.zshrc"; touch "$ZRC"
JHOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
if ! grep -q "# >>> travel-rewards >>>" "$ZRC"; then
  cat >> "$ZRC" <<ZEOF

# >>> travel-rewards >>>
export JAVA_HOME="$JHOME"
export PATH="\$JAVA_HOME/bin:\$PATH"
# <<< travel-rewards <<<
ZEOF
fi
export JAVA_HOME="$JHOME"; export PATH="$JAVA_HOME/bin:$PATH"

say "Testcontainers vs newest Docker Engine API workaround"
if [ ! -f "$HOME/.docker-java.properties" ]; then
  echo "api.version=1.44" > "$HOME/.docker-java.properties"
fi

say "Versions"
java -version 2>&1 | head -1
mvn -v | head -1
git --version
k6 version | head -1
docker --version || echo "docker CLI not on PATH yet: open Docker Desktop first"

say "Done. Open a NEW terminal (so JAVA_HOME loads), start Docker Desktop, then run: make verify-env"
echo "Optional later: IntelliJ IDEA (download from jetbrains.com), Flutter (needed at S28 only)."
