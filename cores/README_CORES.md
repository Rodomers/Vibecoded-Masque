# VbPN — Изолированный модуль ядер (`:cores`)

Модуль `:cores` изолирует все VPN-движки, сетевые протоколы и генераторы конфигов от интерфейса (`:app`).

## Источники ядер (без дублирования)

| Ядро | Протоколы | Источник | Статус |
|---|---|---|---|
| **sing-box-lx (`libbox*.aar`)** *(рекомендуется)* | `VLESS (Reality, mlkem768x25519plus, XHTTP/WS/gRPC)`, `Hysteria2`, `TUIC v5`, `AmneziaWG 2.0/3.x`, `WireGuard`, `VMess`, `Trojan`, `SS`, `MASQUE`, `SOCKS5`, `HTTP` | [Leadaxe/sing-box-lx](https://github.com/Leadaxe/sing-box-lx/releases) | **Основное единое ядро**. Положите `libbox-<version>.aar` (или `libbox-legacy-<version>.aar`) в `cores/libs/` или `app/libs/`. |
| **Встроенное MASQUE HTTP/2** | `MASQUE (RFC 9484 Basic Auth / mTLS)` | Встроено в `:cores` (Kotlin) | Минимальный вес, резерв для 3x-ui / Basic Auth и работы без `libbox*.aar`. |
| **AmneziaWG (`amneziawg*.aar`)** *(локально из GitHub)* | `AmneziaWG 2.0/3.x`, `WireGuard` | [amnezia-vpn/amneziawg-android](https://github.com/amnezia-vpn/amneziawg-android) | Соберите `./gradlew :tunnel:assembleRelease`, переименуйте `tunnel-release.aar` в **`amneziawg-<версия>.aar`** (или `amneziawg.aar`) и положите в **`cores/libs/`** (или `app/libs/`). |
| **Xray-core (`libv2ray.aar`)** *(опционально)* | `VLESS / Reality / mlkem`, `VMess`, `Trojan`, `SS`, `WG`, `SOCKS5`, `HTTP` | GitHub Releases (`2dust/AndroidLibXrayLite`) | **По умолчанию выключен** (`vpn.core.enableXrayAutoDownload=false`), чтобы не дублировать `sing-box-lx`. |

## Куда класть файлы (`.aar`)

Все локальные ядра кладутся в **`cores/libs/`** *(или в `app/libs/`)*:
- **`cores/libs/libbox-<версия>.aar`** (или `libbox.aar`, `libbox-legacy-<версия>.aar`) — единое ядро `Leadaxe/sing-box-lx`.
- **`cores/libs/amneziawg-<версия>.aar`** (или `amneziawg.aar`, `awg-*.aar`) — ваша сборка из `amnezia-vpn/amneziawg-android` (`libwg-go.so`, без `go.Seq`).
- **`cores/libs/libv2ray.aar`** — опциональный резерв Xray-core *(несовместим с `libbox*.aar` в одном APK)*.

> **Совместимость в одном APK (проверяется автоматически по `go/Seq.class` внутри `.aar`):**
> - `libbox*.aar` + `amneziawg*.aar` **из Gradle (`amnezia-vpn/amneziawg-android`, `libwg-go.so`, без `go.Seq`)** — **полностью совместимы** (приложение автоматически перезапускает `:vpn` при переключении между ними).
> - `libbox*.aar` + `libv2ray.aar` (или любой другой `gomobile bind` архив с `go.Seq`) — **нельзя класть вместе**; Gradle оставит только один `go.Seq`-архив (`libbox*.aar` по умолчанию) и выведет предупреждение.

## Как подключить `Leadaxe/sing-box-lx`

1. Скачайте актуальный `libbox-<version>.aar` (для Android 6.0+ / SDK 23+) или `libbox-legacy-<version>.aar` (SDK 21+) со страницы релизов:
   `https://github.com/Leadaxe/sing-box-lx/releases`
2. Скопируйте файл в **`cores/libs/`** (или **`app/libs/`**), **не переименовывая** — Gradle автоматически извлекает версию из имени файла (`libbox-1.14.x-lx.N.aar` → `BuildConfig.SINGBOX_BUNDLED_VERSION`) без ранней загрузки нативной библиотеки `libgojni.so` в UI-процесс.
3. Пересоберите проект (`Build → Make Project` или `./gradlew :app:assembleDebug`). В логе сборки появится строка:
   ```
   [VbPN :app] Active gomobile (go.Seq) core: libbox-<version>.aar (version=...)
   ```
4. В приложении откройте вкладку **Ядро** → подразделы **Версии ядер** и **Поддерживаемые протоколы**.

## Как собрать `amneziawg*.aar` из `amnezia-vpn/amneziawg-android`

1. Клонируйте официальный Android-репозиторий:
   ```bash
   git clone --recursive https://github.com/amnezia-vpn/amneziawg-android.git
   cd amneziawg-android
   ./gradlew :tunnel:assembleRelease
   ```
2. Возьмите готовый **`tunnel/build/outputs/aar/tunnel-release.aar`** (он использует `libwg-go.so` **без `go.Seq`**, поэтому спокойно работает рядом с `libbox.aar`).
3. Переименуйте его, указав версию (например, **`amneziawg-3.1.20260814.aar`** или `amneziawg.aar`), и скопируйте в **`cores/libs/`**.
4. Пересоберите проект — в логе сборки появится:
   ```
   [VbPN :cores] Local AmneziaWG Android AAR detected: amneziawg-<version>.aar.
   ```

## Важно про `gomobile` (`go.Seq` / `libgojni.so`)

Любой `.aar`, собранный через `gomobile bind` (`libbox*.aar`, `libv2ray.aar`), содержит одинаковые классы `go.Seq` и библиотеку `libgojni.so`, поэтому в один APK можно вшить **только одно** `gomobile`-ядро.

`app/build.gradle.kts` выбирает ядро по настройке `vpn.core.gomobileCore` в `gradle.properties`:
- `auto` *(по умолчанию)*: **`libbox*.aar` / `sing-box-lx*.aar`** → опциональный `libv2ray.aar`.
- `singbox` / `xray` / `none`: принудительный выбор конкретного `.aar` (или отключение).

Для уменьшения размера APK под конкретный телефон укажите в `gradle.properties`:
```properties
vpn.core.abiFilter=arm64-v8a
```
