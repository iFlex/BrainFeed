#!/usr/bin/env bash
# BrainFeed dependency installer
# Targets: Ubuntu 22.04 / 24.04, Debian 11 / 12
# Run as root or with sudo privileges.

set -euo pipefail

# ── Colours ──────────────────────────────────────────────────────────────────
RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; CYAN='\033[0;36m'; NC='\033[0m'
info()    { echo -e "${CYAN}[info]${NC}  $*"; }
success() { echo -e "${GREEN}[ok]${NC}    $*"; }
warn()    { echo -e "${YELLOW}[warn]${NC}  $*"; }
die()     { echo -e "${RED}[error]${NC} $*" >&2; exit 1; }

# ── Config (override via env) ─────────────────────────────────────────────────
PG_VERSION="${PG_VERSION:-16}"
JAVA_VERSION="${JAVA_VERSION:-21}"
MAVEN_VERSION="${MAVEN_VERSION:-3.9.9}"
DB_NAME="${DB_NAME:-brainfeed}"
DB_USER="${DB_USER:-brainfeed}"
DB_PASSWORD="${DB_PASSWORD:-}"
STORE_ROOT="${BRAINFEED_STORE_ROOT:-/data/brainfeed-store}"

# ── Guards ────────────────────────────────────────────────────────────────────
[[ "$EUID" -ne 0 ]] && die "Run as root or with sudo:  sudo bash $0"

command -v lsb_release &>/dev/null || apt-get install -y lsb-release -qq

DISTRO_ID=$(lsb_release -is | tr '[:upper:]' '[:lower:]')
DISTRO_CODENAME=$(lsb_release -cs)

[[ "$DISTRO_ID" == "ubuntu" || "$DISTRO_ID" == "debian" ]] \
  || die "Unsupported distro: $DISTRO_ID. This script targets Ubuntu/Debian."

# ── Password prompt ───────────────────────────────────────────────────────────
if [[ -z "$DB_PASSWORD" ]]; then
  echo -e "${YELLOW}No DB_PASSWORD set.${NC} Enter a password for the '${DB_USER}' database user:"
  read -r -s DB_PASSWORD
  [[ -z "$DB_PASSWORD" ]] && die "DB_PASSWORD cannot be empty."
fi

echo ""
info "Installing BrainFeed dependencies"
info "  PostgreSQL  : $PG_VERSION"
info "  pgvector    : latest for pg$PG_VERSION"
info "  Java        : OpenJDK $JAVA_VERSION"
info "  Maven       : $MAVEN_VERSION"
info "  DB name     : $DB_NAME"
info "  DB user     : $DB_USER"
info "  Store root  : $STORE_ROOT"
echo ""

# ── System packages ───────────────────────────────────────────────────────────
info "Updating package index..."
apt-get update -qq

info "Installing prerequisites..."
apt-get install -y -qq \
  curl gnupg ca-certificates lsb-release \
  build-essential git

# ── PostgreSQL ────────────────────────────────────────────────────────────────
if command -v psql &>/dev/null && psql --version | grep -q "PostgreSQL $PG_VERSION"; then
  success "PostgreSQL $PG_VERSION already installed"
else
  info "Adding PostgreSQL apt repository..."
  curl -fsSL https://www.postgresql.org/media/keys/ACCC4CF8.asc \
    | gpg --dearmor -o /etc/apt/trusted.gpg.d/pgdg.gpg

  echo "deb [signed-by=/etc/apt/trusted.gpg.d/pgdg.gpg] \
https://apt.postgresql.org/pub/repos/apt ${DISTRO_CODENAME}-pgdg main" \
    > /etc/apt/sources.list.d/pgdg.list

  apt-get update -qq
  info "Installing PostgreSQL $PG_VERSION..."
  apt-get install -y -qq postgresql-${PG_VERSION}
  success "PostgreSQL $PG_VERSION installed"
fi

# Ensure PostgreSQL is running
systemctl enable postgresql
systemctl start postgresql
success "PostgreSQL service running"

# ── pgvector ──────────────────────────────────────────────────────────────────
if dpkg -l "postgresql-${PG_VERSION}-pgvector" &>/dev/null; then
  success "pgvector already installed"
else
  info "Installing pgvector..."
  apt-get install -y -qq postgresql-${PG_VERSION}-pgvector
  success "pgvector installed"
fi

# ── Java 21 ───────────────────────────────────────────────────────────────────
if java -version 2>&1 | grep -q "openjdk version \"${JAVA_VERSION}"; then
  success "Java $JAVA_VERSION already installed"
else
  info "Installing OpenJDK $JAVA_VERSION..."
  apt-get install -y -qq openjdk-${JAVA_VERSION}-jdk
  update-alternatives --set java \
    "$(update-alternatives --list java | grep "java-${JAVA_VERSION}")"
  success "Java $JAVA_VERSION installed"
fi

JAVA_HOME_PATH=$(dirname $(dirname $(readlink -f $(which java))))
export JAVA_HOME="$JAVA_HOME_PATH"
info "JAVA_HOME: $JAVA_HOME"

# ── Maven ─────────────────────────────────────────────────────────────────────
if command -v mvn &>/dev/null && mvn --version | grep -q "$MAVEN_VERSION"; then
  success "Maven $MAVEN_VERSION already installed"
else
  info "Installing Maven $MAVEN_VERSION..."
  MAVEN_URL="https://archive.apache.org/dist/maven/maven-3/${MAVEN_VERSION}/binaries/apache-maven-${MAVEN_VERSION}-bin.tar.gz"
  curl -fsSL "$MAVEN_URL" | tar -xz -C /opt
  ln -sf "/opt/apache-maven-${MAVEN_VERSION}/bin/mvn" /usr/local/bin/mvn
  success "Maven $MAVEN_VERSION installed at /opt/apache-maven-${MAVEN_VERSION}"
fi

# ── Database setup ────────────────────────────────────────────────────────────
info "Setting up database..."

# Check if user already exists
USER_EXISTS=$(sudo -u postgres psql -tAc "SELECT 1 FROM pg_roles WHERE rolname='${DB_USER}'" 2>/dev/null || echo "")

if [[ "$USER_EXISTS" == "1" ]]; then
  warn "Database user '${DB_USER}' already exists — skipping user creation"
else
  sudo -u postgres psql -c "CREATE USER ${DB_USER} WITH PASSWORD '${DB_PASSWORD}';"
  success "Created database user '${DB_USER}'"
fi

# Check if database already exists
DB_EXISTS=$(sudo -u postgres psql -tAc "SELECT 1 FROM pg_database WHERE datname='${DB_NAME}'" 2>/dev/null || echo "")

if [[ "$DB_EXISTS" == "1" ]]; then
  warn "Database '${DB_NAME}' already exists — skipping database creation"
else
  sudo -u postgres psql -c "CREATE DATABASE ${DB_NAME} OWNER ${DB_USER};"
  sudo -u postgres psql -c "GRANT ALL PRIVILEGES ON DATABASE ${DB_NAME} TO ${DB_USER};"
  success "Created database '${DB_NAME}'"
fi

# Enable pgvector extension
sudo -u postgres psql -d "$DB_NAME" -c "CREATE EXTENSION IF NOT EXISTS vector;" \
  && success "pgvector extension enabled in '${DB_NAME}'"

# Allow the DB user to use the public schema
sudo -u postgres psql -d "$DB_NAME" \
  -c "GRANT ALL ON SCHEMA public TO ${DB_USER};"

# ── Filesystem store ──────────────────────────────────────────────────────────
info "Creating filesystem store at ${STORE_ROOT}..."
mkdir -p "${STORE_ROOT}/articles"
mkdir -p "${STORE_ROOT}/revisions"

# Owned by the user running the harvester — adjust if using a dedicated service user
STORE_OWNER="${SUDO_USER:-$(whoami)}"
chown -R "${STORE_OWNER}:" "${STORE_ROOT}"
chmod -R 750 "${STORE_ROOT}"
success "Store directories created"

# ── Environment summary ───────────────────────────────────────────────────────
echo ""
echo -e "${GREEN}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━${NC}"
echo -e "${GREEN}  Installation complete${NC}"
echo -e "${GREEN}━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━${NC}"
echo ""
echo "  PostgreSQL  $(psql --version)"
echo "  pgvector    $(apt-cache policy postgresql-${PG_VERSION}-pgvector 2>/dev/null | awk '/Installed:/{print $2}')"
echo "  Java        $(java -version 2>&1 | head -1)"
echo "  Maven       $(mvn --version 2>/dev/null | head -1)"
echo ""
echo -e "${YELLOW}Set these environment variables before running the harvester:${NC}"
echo ""
echo "  export BRAINFEED_DB_PASSWORD='${DB_PASSWORD}'"
echo "  export BRAINFEED_STORE_ROOT='${STORE_ROOT}'"
echo ""
echo -e "${YELLOW}JDBC URL:${NC}"
echo "  jdbc:postgresql://localhost:5432/${DB_NAME}"
echo ""
echo -e "${YELLOW}Build and run the harvester:${NC}"
echo "  cd harvester"
echo "  mvn package -q"
echo "  java -jar target/harvester-*.jar"
echo ""
