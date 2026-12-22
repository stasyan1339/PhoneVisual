# PhoneVisual

[Версия для Windows](windows/README.md) · [Сторонние компоненты и лицензии](THIRD_PARTY_NOTICES.md)

PhoneVisual принимает и записывает аналоговое FPV и HDZero. Доступны версии для Windows x64 и Android 10 и новее (arm64-v8a).

## Скачать

Сайт проекта — [pvisual.fpvs.workers.dev](https://pvisual.fpvs.workers.dev).

[![Скачать PhoneVisual.exe для Windows](https://img.shields.io/badge/Windows-Скачать%20EXE-087f78?style=for-the-badge)](https://github.com/stasyan1339/PhoneVisual/releases/download/build-2026-12-20/PhoneVisual.exe)
[![Скачать PhoneVisual.apk для Android](https://img.shields.io/badge/Android-Скачать%20APK-087f78?style=for-the-badge)](https://github.com/stasyan1339/PhoneVisual/releases/download/build-2026-12-20/PhoneVisual.apk)

Файлы и примечания доступны на [странице релиза](https://github.com/stasyan1339/PhoneVisual/releases/tag/build-2026-12-20).

## Скриншоты

### Windows

![PhoneVisual для Windows — выбор канала и диагностика USB](docs/screenshots/windows.png)

### Android

![PhoneVisual для Android — выбор канала и видеопросмотр](docs/screenshots/channels.png)
![PhoneVisual для Android — экран засечки](docs/screenshots/zasechka.png)

## Подключение адаптера в Windows

1. Вставьте адаптер в порт USB 3.0 и запустите **PhoneVisual.exe**.
2. Если в блоке **USB** указан драйвер Realtek, нажмите **Настроить WinUSB** и подтвердите запрос Windows.
3. Если настройка через PhoneVisual не сработала, откройте **Options → List All Devices** в Zadig, выберите свой адаптер, сверив VID:PID с блоком **USB** (у Archer T3U Plus это `2357:0138`), и установите **WinUSB** через **Replace Driver**. [Скачать Zadig](https://zadig.akeo.ie/)
4. Вернитесь в PhoneVisual, нажмите **Обновить** и проверьте, что в блоке **USB** указаны **WinUSB** и **SuperSpeed**. Выберите канал и запустите приём.


Android открывает экран PhoneVisual с вкладками **Channel**, **Засечка** и **Settings**, компактным живым превью справа и полноэкранным режимом по тапу. На Channel доступны сетки, выбор системы, ручное усиление и Scan. В Settings настройки Video и DVR & OSD сгруппированы в две колонки. Экран и нативный тракт адаптированы из fpvDROID на ревизии `0ea3d684297cd23ed4ebc081fa913f9547f5d89a`. Адаптированный код интерфейса находится в `app/src/main/java/lab/phonevisual/receiver`.

## Засечка FPVZasechka

PhoneVisual работает с контроллером [FPVZasechka](https://github.com/stasyan1339/FPVZasechka). Подключите устройство к Wi-Fi контроллера. На Windows нажмите **Подключить** на главном экране, на Android откройте вкладку **Засечка**.

Интеграция добавляет:

- Выбор формата гонки, лимита времени или кругов, старт и остановку.
- Выбор пилота и отображение его канала, таймера, количества кругов, последнего и лучшего времени.
- Звуковые сигналы для событий гонки.
- Автоматическое сохранение DVR лучших кругов выбранного пилота и отчёт о записи при включённом авто-DVR.


## Авторы и компоненты

PhoneVisual использует код fpvDROID, wifi-sdr и Kepyur для USB-приёма и обработки видео. В этом проекте добавлены оболочка Windows, изменения для работы через WinUSB, адаптация интерфейса Android, интеграция с FPVZasehcka и функции DVR. Авторство исходных компонентов сохраняется за их авторами. В уведомлениях перечислены репозитории, закреплённые ревизии, лицензии и требования к исходникам опубликованных сборок. [Уведомления о сторонних компонентах](THIRD_PARTY_NOTICES.md)

Подключите Archer T3U Plus (2357:0138) через USB-C OTG с SuperSpeed и выдайте Android доступ к USB. На вкладке **Channel** выберите аналог, сетку **F** и канал **F5 · 5820 МГц**. Тап по превью раскрывает картинку. Тап по развёрнутому видео показывает кнопку **MENU**. В Settings → Analog sample rate можно выбрать 20 или 40 MS/s для аналога. По умолчанию используется 20 MS/s. При проблемах потока на 40 MS/s движок может перейти на 20 MS/s. HUD показывает фактическую частоту дискретизации. Для живого HDZero и широкополосного автопоиска исходный движок использует 40 MS/s. Без сигнала встроенный рендерер показывает таблицу цветных полос.

**Settings** содержит формат аналогового изображения 4:3 / 16:9, включение HDZero OSD, скрытие повреждённых блоков HDZero и максимальную частоту обновления экрана.

### Автоматическая запись

В Settings включите **Auto DVR**. Запись стартует после захвата видео и сохраняется в Movies/PhoneVisual при выключении Auto DVR, смене канала, длительной потере синхронизации или уходе приложения в фон. **Record HDZero OSD** управляет OSD полётного контроллера HDZero в MP4 независимо от настройки экранного показа. **Record app OSD** добавляет подписи PhoneVisual в MP4. Полноэкранный просмотр показывает канал, частоту, SNR, FPS и статус записи. Аналоговый OSD передатчика уже входит в композитный кадр.

В настройках аналогового видео доступен профиль **Light filters · 20 MS/s**. По умолчанию включены гребенчатый фильтр и сглаживание строк. Аналоговое видео выводится целыми полями.
