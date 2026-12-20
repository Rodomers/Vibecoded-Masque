# Куда класть ядра (`.aar`) для VbPN

Положите оба нужных `.aar` прямо в **`cores/libs/`** *(или в `app/libs/`)* и пересоберите проект.

| Файл | Репозиторий | Как получить |
|---|---|---|
| **`libbox-<версия>.aar`** *(или `libbox.aar`, `libbox-legacy-<версия>.aar`)* | https://github.com/Leadaxe/sing-box-lx/releases | Скачать готовый релиз (`go.Seq` / `libgojni.so`). Объединяет VLESS (вкл. `mlkem768x25519plus`, XHTTP/WS/gRPC), Hysteria2, TUIC v5, AmneziaWG 2.0/3.x, WireGuard, VMess, Trojan, SS, MASQUE. |
| **`amneziawg-<версия>.aar`** *(или `amneziawg.aar`, `tunnel-release.aar`)* | https://github.com/amnezia-vpn/amneziawg-android | Собрать через Gradle: `./gradlew :tunnel:assembleRelease` (получится **`libwg-go.so` без `go.Seq`** — полностью совместим с `libbox.aar`, переименовывать необязательно). |
| **`libv2ray.aar`** *(опционально)* | https://github.com/2dust/AndroidLibXrayLite/releases | Тоже `go.Seq` / `libgojni.so`, поэтому не может линковаться одновременно с `libbox*.aar`. Чтобы собрать APK именно с Xray-core, задайте `vpn.core.gomobileCore=xray` в `gradle.properties` (или `-Pvpn.core.gomobileCore=xray`). |

> **Защита от `Duplicate class go.Seq`:** Gradle автоматически проверяет `classes.jar` каждого `.aar`. Файлы, собранные через `gomobile bind` (`go.Seq`), никогда не подключаются вдвоём.
