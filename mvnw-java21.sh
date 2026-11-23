#!/bin/bash
# A helper script to run Maven commands with Java 21, avoiding Java 26 compatibility issues.

# Varsa learniq-backend/.env dosyasındaki değişkenleri (API anahtarları vb.) yükler.
# .env git'e girmez; anahtarlar komut satırına/terminal geçmişine yazılmaz.
ENV_FILE="$(cd "$(dirname "$0")" && pwd)/.env"
if [ -f "$ENV_FILE" ]; then
  set -a
  # shellcheck disable=SC1090
  . "$ENV_FILE"
  set +a
else
  echo "UYARI: $ENV_FILE bulunamadı (env.example dosyasını .env olarak kopyalayıp doldurun)."
fi
if [ -f "$ENV_FILE" ] && [ -z "$OPENROUTER_API_KEY" ]; then
  echo "UYARI: .env içinde OPENROUTER_API_KEY boş. Dosyayı doldurun (cp env.example .env komutunu TEKRAR çalıştırmayın, dosyanın üzerine yazar)."
fi

export JAVA_HOME=/opt/homebrew/opt/openjdk@21
export PATH="$JAVA_HOME/bin:$PATH"

echo "========================================================"
echo " Using Java version:"
java -version
echo "========================================================"

mvn "$@"
