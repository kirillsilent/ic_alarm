#!/bin/bash
# Запуск: sudo ./install-rpi.sh
# Если вызван через sh — перезапуск через bash (нужен pipefail и массивы)
[ -n "${BASH_VERSION:-}" ] || exec /bin/bash "$0" "$@"
set -euo pipefail

APP_USER="${APP_USER:-pi}"
APP_DIR="${APP_DIR:-/home/${APP_USER}/alarm}"
JAR_VERSION="${JAR_VERSION:-0.1}"
SOURCE_JAR="${SOURCE_JAR:-target/alarm-button-${JAR_VERSION}.jar}"
INSTALL_JAR="${INSTALL_JAR:-alarm-${JAR_VERSION}.jar}"
SERVICE_NAME="${SERVICE_NAME:-alarm.service}"
SYSTEMD_DIR="/etc/systemd/system"
SERVICE_PATH="${SYSTEMD_DIR}/${SERVICE_NAME}"

RELOGIN_REQUIRED=0

log() { echo "==> $*"; }
warn() { echo "WARN: $*" >&2; }
fail() { echo "ERROR: $*" >&2; exit 1; }

require_root() {
  if [[ "${EUID:-$(id -u)}" -ne 0 ]]; then
    fail "Запустите скрипт от root: sudo ./install-rpi.sh"
  fi
}

apt_install_with_retry() {
  local retries=3
  local wait_sec=3
  local i
  for ((i=1; i<=retries; i++)); do
    if apt-get install -y "$@"; then
      return 0
    fi
    if [[ "$i" -lt "$retries" ]]; then
      warn "apt install не удался (попытка ${i}/${retries}), повтор через ${wait_sec}с..."
      sleep "${wait_sec}"
    fi
  done
  return 1
}

ensure_group() {
  local group="$1"
  if ! getent group "${group}" >/dev/null 2>&1; then
    warn "Группа ${group} не найдена."
    return 1
  fi
  if id -nG "${APP_USER}" | tr ' ' '\n' | rg -x "${group}" >/dev/null 2>&1; then
    return 0
  fi
  usermod -aG "${group}" "${APP_USER}"
  RELOGIN_REQUIRED=1
}

pick_source_jar() {
  if [[ -f "${SOURCE_JAR}" ]]; then
    return 0
  fi

  local candidate=""
  for candidate in "target/alarm-${JAR_VERSION}.jar" "target/alarm-button-${JAR_VERSION}.jar"; do
    if [[ -f "${candidate}" ]]; then
      SOURCE_JAR="${candidate}"
      return 0
    fi
  done

  fail "Не найден JAR в target/. Ожидался ${SOURCE_JAR} или target/alarm-${JAR_VERSION}.jar"
}

run_as_app_user() {
  su - "${APP_USER}" -c "$*" >/dev/null 2>&1 || true
}

print_camera_diagnostics() {
  log "Диагностика камеры (Bookworm/libcamera)..."
  if command -v rpicam-hello >/dev/null 2>&1; then
    rpicam-hello --list-cameras || warn "rpicam-hello не смог получить список камер."
  else
    warn "Не найден rpicam-hello. Пакет rpicam-apps обычно ставится в Raspberry Pi OS."
  fi

  if command -v v4l2-ctl >/dev/null 2>&1; then
    v4l2-ctl --list-devices || warn "v4l2-ctl не смог получить список устройств."
  fi

  if [[ ! -e /dev/video0 ]]; then
    warn "/dev/video0 не найден. Проверьте шлейф и включение камеры (raspi-config)."
  fi
}

health_check_service() {
  log "Проверяю состояние сервиса..."
  systemctl --no-pager --full status "${SERVICE_NAME}" || true

  local api_ok=0
  local i
  for ((i=1; i<=15; i++)); do
    if curl -fsS "http://localhost:8080/api/v2/linphone/status" >/dev/null 2>&1; then
      api_ok=1
      break
    fi
    sleep 1
  done

  if [[ "${api_ok}" -eq 1 ]]; then
    log "API доступен: /api/v2/linphone/status"
    curl -fsS "http://localhost:8080/api/v2/linphone/status" || true
    echo
    curl -fsS "http://localhost:8080/api/v2/linphone/devices" || true
    echo
  else
    warn "API не поднялся за 15 секунд. Смотрите: journalctl -u ${SERVICE_NAME} -n 200 --no-pager"
  fi
}
fix_buster_apt() {
  log "Фикс APT для Buster (архивные репы/ключи/дубли/amd64)..."

  # 0) Убираем amd64 (если внезапно включен)
  dpkg --print-foreign-architectures | grep -qx amd64 && dpkg --remove-architecture amd64 || true

  # 1) Убираем дубль Raspberry Pi repo (если есть raspi.list)
  if [[ -f /etc/apt/sources.list.d/raspi.list ]]; then
    sed -i "s|^[[:space:]]*deb[[:space:]]\\+http://archive\\.raspberrypi\\.org/debian|# disabled duplicate: deb http://archive.raspberrypi.org/debian|g" /etc/apt/sources.list.d/raspi.list || true
  fi

  # 2) Готовим sources.list под архивные репы (buster)
  cat >/etc/apt/sources.list <<'EOF'
deb [check-valid-until=no] http://archive.debian.org/debian buster main contrib non-free
deb [check-valid-until=no] http://archive.debian.org/debian-security buster/updates main contrib non-free
deb http://archive.raspberrypi.org/debian buster main
EOF

  # 3) Глобально отключаем Valid-Until (на старых релизах иначе боль)
  cat >/etc/apt/apt.conf.d/99no-check-valid-until <<'EOF'
Acquire::Check-Valid-Until "false";
EOF

  # 4) Ставим инструменты для ключей (разрешаем небезопасный update только на этом шаге)
  apt-get update -o Acquire::Check-Valid-Until=false -o Acquire::AllowInsecureRepositories=true -o Acquire::AllowDowngradeToInsecureRepositories=true || true
  apt-get install -y --no-install-recommends gnupg dirmngr ca-certificates debian-archive-keyring || true

  # 5) Подтягиваем недостающие ключи (buster-era)
  for k in 648ACFD622F3D138 0E98404D386FA1D9 DCC9EFBF77E11517 112695A0E562B32A 54404762BBB6E853; do
    apt-key adv --keyserver keyserver.ubuntu.com --recv-keys "$k" \
      || apt-key adv --keyserver hkps://keys.openpgp.org --recv-keys "$k" \
      || true
  done

  # 6) Финальный чистый update
  apt-get clean
  apt-get update -o Acquire::Check-Valid-Until=false
}

main() {
  require_root
  cd "$(dirname "${BASH_SOURCE[0]}")"

  id -u "${APP_USER}" >/dev/null 2>&1 || fail "Пользователь ${APP_USER} не найден."
  [[ -f "alarm.service" ]] || fail "Не найден файл alarm.service рядом со скриптом."

  export DEBIAN_FRONTEND=noninteractive

  fix_buster_apt

  log "Установка зависимостей..."


  # Критичные пакеты — без них инсталляция должна завершиться ошибкой.
  local required_packages=(
    openjdk-17-jdk
    maven
    linphone-cli
    alsa-utils
    v4l-utils
    libcamera-v4l2
    curl
  )
  apt_install_with_retry "${required_packages[@]}" || fail "Не удалось установить критичные пакеты: ${required_packages[*]}"

  # Полезные пакеты — best effort.
  local optional_packages=(
    wireguard-tools
    pulseaudio
    rpicam-apps
  )
  if ! apt_install_with_retry "${optional_packages[@]}"; then
    warn "Не все optional-пакеты установились: ${optional_packages[*]}"
  fi

  log "Сборка JAR..."
  if [[ -x "./mvnw" ]]; then
    ./mvnw -q package -DskipTests
  else
    mvn -q package -DskipTests
  fi

  pick_source_jar

  log "Подготовка директории приложения: ${APP_DIR}"
  mkdir -p "${APP_DIR}" "${APP_DIR}/data"

  log "Копирую JAR ${SOURCE_JAR} -> ${APP_DIR}/${INSTALL_JAR}"
  cp "${SOURCE_JAR}" "${APP_DIR}/${INSTALL_JAR}"

  log "Копирую конфиги по умолчанию (без перезаписи существующих)..."
  if [[ -f "data/config.json" && ! -f "${APP_DIR}/data/config.json" ]]; then
    cp "data/config.json" "${APP_DIR}/data/config.json"
  fi
  if [[ -f "data/plan.png" && ! -f "${APP_DIR}/data/plan.png" ]]; then
    cp "data/plan.png" "${APP_DIR}/data/plan.png"
  fi
  if [[ -f "src/main/resources/application.yml" && ! -f "${APP_DIR}/application.yml" ]]; then
    cp "src/main/resources/application.yml" "${APP_DIR}/application.yml"
  fi

  log "Добавляю ${APP_USER} в группы gpio/video/audio..."
  ensure_group "gpio" || true
  ensure_group "video" || true
  ensure_group "audio" || true

  log "Устанавливаю systemd unit (${SERVICE_NAME})..."
  local tmp_unit
  tmp_unit="$(mktemp)"
  sed \
    -e "s|^User=.*|User=${APP_USER}|g" \
    -e "s|^WorkingDirectory=.*|WorkingDirectory=${APP_DIR}|g" \
    -e "s|pkill -u pi -x linphonec|pkill -u ${APP_USER} -x linphonec|g" \
    "alarm.service" > "${tmp_unit}"
  install -m 0644 "${tmp_unit}" "${SERVICE_PATH}"
  rm -f "${tmp_unit}"

  log "Выставляю владельца ${APP_USER}:${APP_USER} для ${APP_DIR}"
  chown -R "${APP_USER}:${APP_USER}" "${APP_DIR}"

  log "Останавливаю старый linphonec (если остался от предыдущих запусков)..."
  run_as_app_user "linphonecsh exit"

  log "Перечитываю systemd и запускаю сервис..."
  systemctl daemon-reload
  systemctl enable "${SERVICE_NAME}"
  systemctl restart "${SERVICE_NAME}"

  print_camera_diagnostics
  health_check_service

  echo
  echo "Готово:"
  echo "  User:      ${APP_USER}"
  echo "  App dir:   ${APP_DIR}"
  echo "  JAR:       ${APP_DIR}/${INSTALL_JAR}"
  echo "  Config:    ${APP_DIR}/data/config.json"
  echo "  Service:   ${SERVICE_NAME}"
  echo "  Logs:      journalctl -u ${SERVICE_NAME} -n 200 --no-pager"
  echo "  API check: curl http://localhost:8080/api/v2/linphone/devices"
  echo "  Camera:    rpicam-hello --list-cameras && v4l2-ctl --list-devices"
  if [[ "${RELOGIN_REQUIRED}" -eq 1 ]]; then
    echo
    echo "ВАЖНО: пользователь ${APP_USER} добавлен в новые группы."
    echo "Нужен reboot или новый login session, иначе доступ к GPIO/камере/аудио может быть ограничен."
  fi
}

main "$@"

