# VbPN — Изолированный модуль ядер (`:cores`)

Модуль `:cores` изолирует все VPN-движки, сетевые протоколы и генераторы конфигов от интерфейса (`:app`).

## Источники ядер

| Ядро | Протоколы | Источник | Как подключить |
|---|---|---|---|
| **Встроенное MASQUE HTTP/2** | `MASQUE (RFC 9484)` | Встроено в `:cores` (Kotlin) | Работает всегда из коробки |
| **Go `masque.aar`** | `MASQUE (QUIC HTTP/3 + mTLS)` | `app/libs/masque.aar` (`Next1971/masque-vpn`) | Уже встроено в проект |
| **AmneziaWG / WireGuard** | `AmneziaWG (AWG)`, `WireGuard` | Maven Central (`com.zaneschepke:amneziawg-android:2.3.7`) | Подключается автоматически (`vpn.core.enableAmneziaWg=true`) |
| **Xray-core (`libv2ray.aar`)** | `VLESS / Reality`, `VMess`, `Trojan`, `SS`, `WG`, `SOCKS5`, `HTTP` | GitHub Releases (`2dust/AndroidLibXrayLite`) | `./gradlew :cores:downloadVpnCores` |
| **sing-box (`libbox.aar`)** | `Hysteria2`, `TUIC v5`, `VLESS`, `VMess`, `Trojan`, `SS`, `WG` | Локальная сборка через `gomobile` или свой URL | Положить `libbox.aar` в `cores/libs/` или задать `vpn.core.singBoxAarUrl` |

## Важно про `gomobile` (`go.Seq` / `libgojni.so`)

Любой `.aar`, собранный через `gomobile bind` (`libbox.aar`, `libv2ray.aar`, `masque.aar`), содержит одинаковые классы `go.Seq` и библиотеку `libgojni.so`, поэтому в один APK можно вшить **только одно** `gomobile`-ядро.

`app/build.gradle.kts` автоматически выбирает одно ядро по настройке `vpn.core.gomobileCore` в `gradle.properties`:
- `auto` *(по умолчанию)*: `libbox.aar` → `libv2ray.aar` → `masque.aar`.
- `singbox` / `xray` / `masque`: принудительный выбор конкретного `.aar`.

При этом **встроенное MASQUE HTTP/2 ядро** и **AmneziaWG/WireGuard из Maven Central** не используют `gomobile` (`libgojni.so`) и **всегда работают одновременно** с `libbox.aar` — то есть в одном APK с `libbox.aar` работают сразу все протоколы (MASQUE + AmneziaWG/WG + Hysteria2 + TUIC + VLESS/Reality + VMess + Trojan + Shadowsocks)!

---

## Быстрое скачивание Xray-core (`libv2ray.aar`)

Из корня проекта (или в терминале Android Studio):

```bash
./gradlew :cores:downloadVpnCores
```

Задача скачает официальный `libv2ray.aar` (тег задаётся в `gradle.properties` через `vpn.core.xrayReleaseTag=v26.12.11`) в папку `cores/libs/`. После этого просто пересоберите APK — Xray-core подключится автоматически.

Для уменьшения размера APK под конкретный телефон укажите в `gradle.properties`:
```properties
vpn.core.abiFilter=arm64-v8a
```

---

## Пошаговая инструкция сборки `sing-box` (`libbox.aar`) для Hysteria2 и TUIC v5

Официальный `SagerNet/sing-box` не публикует готовый `libbox.aar` в Maven Central, поэтому его нужно один раз собрать из исходников с помощью Go + Android NDK.

### Что понадобится (Linux / macOS / WSL2 / Windows)
1. **Go 1.23+** — https://go.dev/dl/
2. **Java 17 (JDK)** — можно использовать JDK, встроенный в Android Studio
3. **Android SDK и NDK (r26+ / r27+)** — установите через Android Studio → *SDK Manager → SDK Tools → NDK (Side by side)*
4. **Git**

### Шаг 1. Задайте переменные окружения

**Linux / macOS / WSL2:**
```bash
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"   # укажите свою папку из $ANDROID_HOME/ndk/
export PATH="$PATH:$(go env GOPATH)/bin"
```

**Windows (PowerShell):**
```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_NDK_HOME = "$env:ANDROID_HOME\ndk\27.2.12479018"
$env:PATH += ";$(go env GOPATH)\bin"
```

### Шаг 2. Установите форк `gomobile` от SagerNet
> Важно: sing-box использует собственный форк `gomobile` для корректного биндинга `PlatformInterface`.

```bash
go install -v github.com/sagernet/gomobile/cmd/gomobile@v0.1.8
go install -v github.com/sagernet/gomobile/cmd/gobind@v0.1.8
gomobile init
```

### Шаг 3. Клонируйте `sing-box` и соберите `libbox.aar`

```bash
git clone --depth 1 https://github.com/SagerNet/sing-box.git
cd sing-box
```

Сборка универсального `libbox.aar` (с поддержкой QUIC, uTLS, Reality, Hysteria2, TUIC, WireGuard, gVisor TUN):
```bash
go run ./cmd/internal/build_libbox -target android
```

> Если нужен быстрый билд только под современный телефон (`arm64-v8a`) для минимального веса APK:
> ```bash
> gomobile bind -v -androidapi 24 -target android/arm64 \
>   -javapkg=io.nekohasekai \
>   -tags="with_gvisor,with_quic,with_dhcp,with_wireguard,with_utls,with_clash_api" \
>   -trimpath -ldflags="-s -w -buildid=" \
>   -o libbox.aar \
>   ./experimental/libbox
> ```

### Шаг 4. Вставьте `libbox.aar` в проект VbPN

1. Скопируйте полученный файл `libbox.aar` в папку:
   ```
   cores/libs/libbox.aar
   ```
   *(альтернативно можно загрузить его в свой GitHub Release и прописать прямую ссылку в `gradle.properties` → `vpn.core.singBoxAarUrl=https://...`)*
2. Пересоберите проект в Android Studio (`Build → Make Project` или `./gradlew :app:assembleDebug`).
3. Откройте вкладку **Ядро** в приложении **VbPN** — напротив **sing-box (SagerNet/libbox)** появится зелёный статус **«Подключено · активно»**, а протоколы **Hysteria2** и **TUIC v5** начнут работать автоматически.
