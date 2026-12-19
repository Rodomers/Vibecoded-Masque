# Куда класть ядра (`.aar`) для VbPN

Положите нужные файлы прямо в эту папку **`cores/libs/`** (или в `app/libs/`) и пересоберите проект.

| Файл | Репозиторий | Зачем нужен |
|---|---|---|
| **`libbox-<версия>.aar`** *(или `libbox.aar`, `libbox-legacy-<версия>.aar`)* | https://github.com/Leadaxe/sing-box-lx/releases | **Основное единое ядро**: VLESS (вкл. `mlkem768x25519plus`, XHTTP/WS/gRPC), Hysteria2, TUIC v5, AmneziaWG 2.0/3.x, WireGuard, VMess, Trojan, Shadowsocks, MASQUE |
| **`amneziawg-<версия>.aar`** *(или `amneziawg.aar`, `awg-*.aar`)* | https://github.com/amnezia-vpn/amneziawg-android | **Ваша локальная сборка AmneziaWG**: как только файл окажется здесь, Gradle **автоматически отключит** сторонний форк из Maven Central (`2.3.7`), чтобы не было конфликта классов и `libam-go.so` |
| **`libv2ray.aar`** *(опционально)* | https://github.com/2dust/AndroidLibXrayLite/releases | **Резерв Xray-core** — не нужен, если используется `sing-box-lx` (с `libbox*.aar` одновременно не связывается из-за общего `go.Seq` / `libgojni.so`) |

> **Совет:** не убирайте версию из имени файла (например, `libbox-1.14.2-lx.3.aar`, `amneziawg-3.1.20260814.aar`) — так VbPN определит и покажет точную версию в разделе «Версии ядер» без ранней загрузки нативных библиотек в UI-процесс.
> **Важно:** `libbox*.aar` и `amneziawg*.aar` **совместимы друг с другом** в одном APK (у них разные нативные библиотеки: `libgojni.so` и `libam-go.so`). А вот `libbox*.aar` и `libv2ray.aar` вместе вшить нельзя.
