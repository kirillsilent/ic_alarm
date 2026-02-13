#!/usr/bin/env bash
# Проверка воспроизведения гудка на разных устройствах.
# Запуск от пользователя pi: ./scripts/test-beep-device.sh
# WAV по умолчанию: /home/pi/alarm/data/beep.wav

WAV="${1:-/home/pi/alarm/data/beep.wav}"

echo "=== 1. Список устройств воспроизведения (aplay -l) ==="
aplay -l

echo ""
echo "=== 2. Список устройств по имени (aplay -L) ==="
aplay -L

echo ""
echo "=== 3. Воспроизведение на устройстве по умолчанию ==="
echo "Команда: aplay -q $WAV"
if [[ -f "$WAV" ]]; then
  aplay -q "$WAV" && echo "OK (default)" || echo "FAIL (default)"
else
  echo "Файл не найден: $WAV"
fi

echo ""
echo "=== 4. Пример явного устройства (подставьте свои CARD,DEV из шага 1) ==="
echo "  aplay -q -D plughw:1,0 $WAV   # карта 1, устройство 0 (USB часто бывает 1,0)"
echo "  aplay -q -D plughw:0,0 $WAV   # карта 0, устройство 0 (встроенный)"
echo ""
echo "Если гудок был на шаге 3 (default), но из сервиса нет звука:"
echo "  1. Узнайте номер карты: в выводе «aplay -l» найдите нужную карту (например card 1: USB [ALSA...])."
echo "  2. В /etc/systemd/system/alarm.service раскомментируйте и задайте: Environment=ALSA_CARD=1"
echo "  3. Выполните: sudo systemctl daemon-reload && sudo systemctl restart alarm.service"
echo ""
echo "Либо укажите устройство явно в application.yml: gpio.beep-alsa-device: plughw:1,0"
