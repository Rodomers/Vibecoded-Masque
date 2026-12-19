# VbPN — Изолированный модуль ядер (`:cores`)

Модуль `:cores` изолирует все VPN-движки, сетевые протоколы и генераторы конфигов от интерфейса (`:app`).

## Источники ядер (без дублирования)

| Ядро | Протоколы | Источник | Статус |
|---|---|---|---|
| **sing-box-lx (`libbox*.aar`)** *(рекомендуется)* | `VLESS (Reality, mlkem768x25519plus, XHTTP/WS/gRPC)`, `Hysteria2`, `TUIC v5`, `AmneziaWG 2.0/3.x`, `WireGuard`, `VMess`, `Trojan`, `SS`, `MASQUE`, `SOCKS5`, `HTTP` | [Leadaxe/sing-box-lx](https://github.com/Leadaxe/sing-box-lx/releases) | **Основное единое ядро**. Положите `libbox-<version>.aar` (или `libbox-legacy-<version>.aar`) в `cores/libs/` или `app/libs/`. |
| **Встроенное MASQUE HTTP/2** | `MASQUE (RFC 9484 Basic Auth / mTLS)` | Встроено в `:cores` (Kotlin) | Минимальный вес, резерв для 3x-ui / Basic Auth и работы без `libbox*.aar`. |
| **AmneziaWG / WireGuard** *(резерв)* | `AmneziaWG`, `WireGuard` | Maven Central (`com.zaneschepke:amneziawg-android:2.3.7`) | Сторонний форк (официальный `amnezia-vpn/amneziawg-android` **не публикуется** в Maven Central, а `amneziawg-go` — Go-модуль). При наличии `sing-box-lx` используется `libbox*.aar`. |
| **Xray-core (`libv2ray.aar`)** *(опционально)* | `VLESS / Reality / mlkem`, `VMess`, `Trojan`, `SS`, `WG`, `SOCKS5`, `HTTP` | GitHub Releases (`2dust/AndroidLibXrayLite`) | **По умолчанию выключен** (`vpn.core.enableXrayAutoDownload=false`), чтобы не дублировать `sing-box-lx`. |

## Как подключить `Leadaxe/sing-box-lx`

1. Скачайте актуальный `libbox-<version>.aar` (для Android 6.0+ / SDK 23+) или `libbox-legacy-<version>.aar` (SDK 21+) со страницы релизов:
   `https://github.com/Leadaxe/sing-box-lx/releases`
2. Скопируйте файл в **`cores/libs/`** (или **`app/libs/`**), **не переименовывая** — Gradle автоматически извлекает версию из имени файла (`libbox-1.14.x-lx.N.aar` → `BuildConfig.SINGBOX_BUNDLED_VERSION`) без ранней загрузки нативной библиотеки `libgojni.so` в UI-процесс.
3. Пересоберите проект (`Build → Make Project` или `./gradlew :app:assembleDebug`). В логе сборки появится строка:
   ```
   [VbPN :app] Active gomobile core: libbox-<version>.aar (source=singbox, version=...)
   ```
4. В приложении откройте вкладку **Ядро** → подразделы **Версии ядер** и **Поддерживаемые протоколы**.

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
- Использование единого `Leadaxe/sing-box-lx` решает проблему напрямую, так как в него уже встроен транспорт AmneziaWG 2.0/3.x (`jc`, `jmin`, `jmax`, `s1..s4`, `h1..h4`, `i1..i5`, `j1..j3`, `itime`).
