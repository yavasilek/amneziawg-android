# AmneziaWG Rust для Android

Неофициальная версия для телефонов и складных экранов. [Скачать APK из Releases](https://github.com/yavasilek/amneziawg-android/releases). Русский интерфейс, Android 7.0 и новее, ARM64 и x86-64.

## Установка и перенос

Пакет `org.amnezia.awg.rust` ставится рядом с `org.amnezia.awg`. У приложений разные хранилища и подписи.

1. В прежнем клиенте откройте «Настройки» → «Экспорт туннелей в zip-файл». Сохраните архив локально. В нём находятся закрытые ключи.
2. В AmneziaWG Rust нажмите «Добавить туннель» → «Импорт из файла или ZIP». Поддерживаются файлы .conf, архивы и QR-коды с камеры или изображения. Повторный импорт добавляет копию с новым именем.
3. Отключите старый VPN. Включите нужный профиль, дайте Android разрешение и дождитесь счётчиков трафика. Пока сервер не ответил, приложение показывает ожидание.
4. Проверьте нужные сайты или внутренние ресурсы. Удалите незашифрованный архив из общих файлов и корзины.

## Что входит в 3.1.6-rc.1

- Rust формирует экраны по доступной ширине окна. На главном экране список всегда занимает всю ширину. При выборе профиля в окнах от 840 dp рядом открывается вторая панель. Системные панели и вырезы учитываются отдельно.
- Конфигурации, безопасные имена, проверка и запись ZIP, выбор маршрута, обработка IPv4 и IPv6, таймеры и счётчики реализованы в [rust/src](rust/src). Протокол обеспечивает [awgtun 0.12.0](https://github.com/AYastrebov/awgtun/tree/738ce7e26b520dd621571e913a53bdc9795fc2f5) по конкретной ревизии. В сборке отсутствуют прежние Kotlin UI и Go-бэкенд.
- [Android](android/src/main/java/org/amnezia/awg/rust) связывает Rust через JNI с Activity, системными виджетами, VpnService, уведомлениями, выбором файлов, ZXing и подтверждением личности на устройствах с блокировкой. Профили хранятся в закрытом каталоге приложения без системного резервного копирования. Сам файл профилей не имеет отдельного шифрования.
- Плитка быстрых настроек переключает последний использованный профиль. В меню можно включить восстановление ранее активного VPN после перезагрузки. По умолчанию оно выключено.
- Клиентский режим с явными Endpoint и AllowedIPs. При подключении выбирается первый адрес DNS для каждого сервера. При смене сети может понадобиться переподключение. В этой версии нет режима сервера с роумингом, отдельного Android TV UI, root/ядра Linux и автоматического обновления. Для редактирования используется текст .conf.

## Воспроизведение сборки

На Linux x86-64 нужны JDK 17, Android SDK 36, Build Tools 36.0.0, NDK 28.2.13676358, стабильный Rust с rustup. Подмодули старого клиента для новой версии не требуются.

```sh
export ANDROID_NDK_HOME="$ANDROID_SDK_ROOT/ndk/28.2.13676358"
bash ci/build-rust.sh aarch64-linux-android:arm64-v8a x86_64-linux-android:x86_64
```

Сценарий запускает тесты Rust, включая обмен пакетами через loopback с имитацией TUN, затем собирает библиотеки и APK. В [Actions](.github/workflows/rust.yml) эмулятор Android 15 проверяет переходы между окнами 1418×1536 и 1080×1920. Реальные устройства, операторская сеть и доступность конкретного VPN-сервера требуют отдельной проверки.

Готовый неподписанный APK находится в `android/build/outputs/apk/release/`. Для локальной подписи нужен PKCS#12 с псевдонимом `awg`. Пароль вводится интерактивно или берётся из приватного файла по пути `AWG_PASS_FILE`. Не добавляйте ключи, пароли и VPN-профили в git.

```sh
java -cp 'android/build/signing-kit/*' ci/SignApk.java /private/awg.p12 android/build/outputs/apk/release/*-unsigned.apk AmneziaWG-Rust.apk
```

SHA-256 сертификата выпусков этой ветки — `F26BB537123962DDA96E88F34E102D01BC51D1ED9A83E24F045DA4CA6D18F497`.

---

## Исходный Android-клиент

Каталоги `ui/` и `tunnel/` сохранены для сравнения с upstream. Ниже инструкция оригинала.

### Android GUI for [AmneziaWG](https://amnezia.org/learn-more/31_amneziawg)

**[Download from the Play Store](https://play.google.com/store/apps/details?id=org.amnezia.awg)**

This is an Android GUI for [AmneziaWG](https://amnezia.org/learn-more/31_amneziawg).

### Building

```
$ git clone --recurse-submodules https://github.com/amnezia-vpn/amneziawg-android
$ cd amneziawg-android
$ ./gradlew assembleRelease
```

macOS users may need [flock(1)](https://github.com/discoteq/flock).
