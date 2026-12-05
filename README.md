# 1333 Monitor

Накамерный монитор для Canon EOS R6 Mark II на Android (Galaxy S9 и новее).

- Подключение: USB-C (PTP, камера пишет на карту) или Wi-Fi (Canon CCAPI), плюс демо-режим.
- LUT (.cube) на GPU + встроенный C-Log3 → Rec.709.
- Зебра, false color, фокус-пикинг, ч/б, гистограмма RGB, вейвформ.
- Сетка, safe-зоны, рамки 9:16 / 4:5 / 1:1 / 1.85 / 2.39, десквиз анаморфа.
- Управление: ISO, выдержка, диафрагма, баланс белого, Кельвины, REC.

APK собирается автоматически в GitHub Actions при каждом пуше и публикуется в релизе `latest`.

## Windows (Wi-Fi)

`windows/` — версия для ПК: `1333-Monitor.exe` поднимает локальный сервер, общается с камерой по Canon CCAPI
и открывает окно монитора (Edge/Chrome, WebGL2). Сборка — workflow «Build Windows», релиз `windows`.
Проверка без камеры: `python windows/tools/fake_camera.py`, затем в мониторе IP `127.0.0.1`.
