# VbPN — Изолированный модуль ядер (`:cores`)

Модуль `:cores` изолирует все VPN-движки, сетевые протоколы и генераторы конфигов от интерфейса (`:app`).

## Источники ядер (без дублирования)

| Ядро | Протоколы | Источник | Статус |
|---|---|---|---|
| **sing-box-lx (`libbox*.aar`)** *(рекомендуется)* | `VLESS (Reality, mlkem768x25519plus, XHTTP/WS/gRPC)`, `Hysteria2`, `TUIC v5`, `AmneziaWG 2.0/3.x`, `WireGuard`, `VMess`, `Trojan`, `SS`, `MASQUE`, `SOCKS5`, `HTTP` | [Leadaxe/sing-box-lx](https://github.com/Leadaxe/sing-box-lx/releases) | **Основное единое ядро**. Положите `libbox-<version>.aar` (или `libbox-legacy-<version>.aar`) в `cores/libs/` или `app/libs/`. |
| **Встроенное MASQUE HTTP/2** | `MASQUE (RFC 9484 Basic Auth / mTLS)` | Встроено в `:cores` (Kotlin) | Минимальный вес, резерв для 3x-ui / Basic Auth и работы без `libbox*.aar`. |
| **AmneziaWG (своя сборка `.aar`)** *(опционально)* | `AmneziaWG 2.0/3.x`, `WireGuard` | [amnezia-vpn/amneziawg-android](https://github.com/amnezia-vpn/amneziawg-android) | Положите **`amneziawg-<версия>.aar`** (или `amneziawg.aar`, `awg-*.aar`, `amnezia-wg-*.aar`, `tunnel-amnezia-*.aar`) в **`cores/libs/`** или **`app/libs/`**. Gradle **автоматически отключит** сторонний форк Maven `2.3.7` и переключит маршрутизацию AWG/WG на ваш `.aar`. |
| **AmneziaWG / WireGuard** *(резерв Maven)* | `AmneziaWG`, `WireGuard` | Maven Central (`com.zaneschepke:amneziawg-android:2.3.7`) | Сторонний форк (используется только если нет локального `amneziawg*.aar` и нет `libbox*.aar`). |
| **Xray-core (`libv2ray.aar`)** *(опционально)* | `VLESS / Reality / mlkem`, `VMess`, `Trojan`, `SS`, `WG`, `SOCKS5`, `HTTP` | GitHub Releases (`2dust/AndroidLibXrayLite`) | **По умолчанию выключен** (`vpn.core.enableXrayAutoDownload=false`), чтобы не дублировать `sing-box-lx`. |

## Куда класть файлы (`.aar`)

Все локальные ядра кладутся в **`cores/libs/`** *(или в `app/libs/`)*:
- **`cores/libs/libbox-<версия>.aar`** (или `libbox.aar`, `libbox-legacy-<версия>.aar`) — единое ядро `Leadaxe/sing-box-lx`.
- **`cores/libs/amneziawg-<версия>.aar`** (или `amneziawg.aar`, `awg-*.aar`) — ваша собственная сборка `amnezia-vpn/amneziawg-android`.
- **`cores/libs/libv2ray.aar`** — опциональный резерв Xray-core *(несовместим с `libbox*.aar` в одном APK)*.

> **Совместимость в одном APK:**
> - `libbox*.aar` + `amneziawg*.aar` — **можно класть вместе** (у них разные нативные библиотеки: `libgojni.so` и `libam-go.so`, а приложение автоматически перезапускает изолированный процесс `:vpn` при переключении между ними).
> - `libbox*.aar` + `libv2ray.aar` — **нельзя класть вместе** (оба содержат `go.Seq` / `libgojni.so`, Gradle автоматически выберет один согласно `vpn.core.gomobileCore`).

## Как подключить `Leadaxe/sing-box-lx`

1. Скачайте актуальный `libbox-<version>.aar` (для Android 6.0+ / SDK 23+) или `libbox-legacy-<version>.aar` (SDK 21+) со страницы релизов:
   `https://github.com/Leadaxe/sing-box-lx/releases`
2. Скопируйте файл в **`cores/libs/`** (или **`app/libs/`**), **не переименовывая** — Gradle автоматически извлекает версию из имени файла (`libbox-1.14.x-lx.N.aar` → `BuildConfig.SINGBOX_BUNDLED_VERSION`) без ранней загрузки нативной библиотеки `libgojni.so` в UI-процесс.
3. Пересоберите проект (`Build → Make Project` или `./gradlew :app:assembleDebug`). В логе сборки появится строка:
   ```
   [VbPN :app] Active gomobile core: libbox-<version>.aar (version=...)
   ```
4. В приложении откройте вкладку **Ядро** → подразделы **Версии ядер** и **Поддерживаемые протоколы**.

## Как подключить свою сборку AmneziaWG (`amneziawg*.aar`)

1. Соберите `.aar` из [`amnezia-vpn/amneziawg-android`](https://github.com/amnezia-vpn/amneziawg-android) (поддерживаются оба пакета JNI: `org.amnezia.awg.backend.GoBackend` и `org.amnezia.awg.GoBackend`, а также расширенные поля AWG 3.x без усечения).
2. Назовите файл, сохранив версию (например, **`amneziawg-3.1.20260814.aar`** или `amneziawg.aar`), и скопируйте в **`cores/libs/`**.
3. Пересоберите проект — Gradle автоматически отключит Maven-форк `2.3.7` и выведет в логе сборки:
   ```
   [VbPN :cores] Local AmneziaWG AAR detected: amneziawg-<version>.aar — skipping Maven Central 2.3.7 fork.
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

## Почему официальный `amnezia-vpn/amneziawg-android` не подключён через Maven

- Репозиторий [`amnezia-vpn/amneziawg-android`](https://github.com/amnezia-vpn/amneziawg-android) не публикует артефакты в Maven Central (последний релиз в Maven — сторонний форк `com.zaneschepke:amneziawg-android:2.3.7`).
- Репозиторий [`amnezia-vpn/amneziawg-go`](https://github.com/amnezia-vpn/amneziawg-go) — это исходный Go-модуль, а не готовая Android-библиотека.
- Вы можете либо положить свою сборку `amneziawg-<версия>.aar` в `cores/libs/`, либо использовать встроенный в `Leadaxe/sing-box-lx` транспорт AmneziaWG 2.0/3.x.
