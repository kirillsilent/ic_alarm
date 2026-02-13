**Daemon service file**

Для запуска приложения как systemd-сервиса используйте файл из репозитория:

- `alarm.service` — unit для systemd
- `install-rpi.sh` — установка зависимостей, сборка JAR и установка сервиса

**Зависимости (чтобы приложение видело аудио и видео):**

| Назначение | Пакет | Зачем |
|------------|--------|--------|
| Звонки SIP, аудио/видео | `linphone-cli` | `linphonecsh`, `linphonec` — список устройств и звонки |
| Звук (микрофон, динамик) | `alsa-utils` | `arecord -l`, `aplay -l` — список карт ALSA |
| Камера | `v4l-utils` | доступ к `/dev/video*`, V4L2 |
| Группы пользователя | — | пользователь сервиса должен быть в группах `gpio` (кнопка) и `video` (камера) |

Без `linphone-cli` приложение не сможет звонить и не получит список устройств от Linphone. Без `alsa-utils` сканер не увидит звуковые карты (если Linphone тоже пустой). Без группы `video` доступ к камере может быть запрещён. После добавления в группу нужна перезагрузка или новый вход в систему.

**Камера Raspberry Pi v2 (CSI по шлейфу):** включите камеру в `sudo raspi-config` → Interface Options → Camera. Пользователь сервиса должен быть в группе `video`. В настройках устройств можно указать камеру: **V4L2: /dev/video0** (как в списке Linphone), **/dev/video0**, **unicam** или **unicam-image** — код подставит первое подходящее устройство из `webcam list`. Если Linphone не видит камеру или показывает «no webcam», попробуйте включить legacy-камеру: в `/boot/config.txt` закомментируйте `camera_auto_detect=1`, добавьте `start_x=1` и `gpu_mem=128`, перезагрузка.

Установка на Raspberry Pi:

```bash
sudo ./install-rpi.sh
sudo systemctl status alarm.service
```

### Что делает установщик

`install-rpi.sh` теперь рассчитан на развёртывание "с коробки" на нескольких Raspberry Pi и делает:

- проверку root-запуска и существования пользователя (по умолчанию `pi`);
- установку критичных пакетов: `openjdk-17-jdk`, `maven`, `linphone-cli`, `alsa-utils`, `v4l-utils`, `libcamera-v4l2`, `curl`;
- best-effort установку полезных пакетов: `wireguard-tools`, `pulseaudio`, `rpicam-apps`;
- сборку JAR, копирование в рабочую директорию сервиса;
- копирование дефолтных конфигов **без перезаписи** существующих (`data/config.json`, `application.yml`);
- добавление пользователя сервиса в группы `gpio`, `video`, `audio`;
- установку/обновление unit-файла systemd с подстановкой `User`, `WorkingDirectory` и корректным `pkill -u <user> linphonec`;
- автоматическую диагностику камеры (`rpicam-hello --list-cameras`, `v4l2-ctl --list-devices`) и API health-check после старта.

### Параметры установщика (через env)

Можно переопределить стандартные значения:

```bash
sudo APP_USER=pi APP_DIR=/home/pi/alarm ./install-rpi.sh
```

Поддерживаются:
- `APP_USER` (по умолчанию `pi`)
- `APP_DIR` (по умолчанию `/home/<APP_USER>/alarm`)
- `JAR_VERSION` (по умолчанию `0.1`)
- `SOURCE_JAR` (по умолчанию `target/alarm-button-<JAR_VERSION>.jar`)
- `INSTALL_JAR` (по умолчанию `alarm-<JAR_VERSION>.jar`)
- `SERVICE_NAME` (по умолчанию `alarm.service`)

### Рекомендация для тиражирования

Для каждой новой Raspberry Pi после запуска установщика:

1. Перезагрузите устройство (чтобы применились новые группы `video/gpio/audio` для пользователя).
2. Проверьте камеру:
   - `rpicam-hello --list-cameras`
   - `v4l2-ctl --list-devices`
3. Проверьте сервис и API:
   - `systemctl status alarm.service`
   - `curl http://localhost:8080/api/v2/linphone/devices`
4. Сделайте тестовый звонок на внутренний номер и проверьте, что видео есть с двух сторон.

Приложение устанавливается в `/home/pi/alarm/`, JAR: `alarm-0.1.jar`.

**Сборка и обновление сервиса** (JAR собирается в `target/`, сервис берёт его из `/home/pi/alarm/`):

```bash
cd /home/pi/project && mvn -q package -DskipTests && cp target/alarm-0.1.jar /home/pi/alarm/ && sudo systemctl restart alarm.service
```

**Итого на Raspberry Pi:**
- **GPIO** включён (`gpio.enabled: true`).
- **Linphone** — приложение поднимает демон `linphonec` с конфигом `~/.linphonerc-project` (UDP порт 5070 по умолчанию). При остановке сервиса (`systemctl stop alarm.service`) демон linphone завершается (ExecStopPost), порт освобождается.
- Ручной запуск `linphonec`/`linphonecsh` при остановленном сервисе использует порт 5060 по умолчанию и не конфликтует с alarm.
# ic_alarm
# ic_alarm
# ic_alarm
