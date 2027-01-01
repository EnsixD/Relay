const english={
  "Подключение изменилось во время проверки.":"Connection changed during the check.",
  "Перенаправление TCP":"TCP redirection",
  "Сначала включите системный прокси.":"Enable the system proxy first.",
  "Новые соединения открытых приложений. Требуются права администратора.":"New connections in open apps. Requires administrator approval.",
  "Установите пакет Relay для Arch, nftables и polkit.":"Install the Relay Arch package, nftables and polkit.",
  "Не удалось включить перенаправление TCP. Проверьте разрешение и nftables.":"Could not redirect TCP. Check authorization and nftables.",
  "Не удалось обновить правила.":"Could not update routing rules.",
  "Для приложений, которые игнорируют системный прокси, включите «Перенаправление TCP». После подтверждения новые TCP-соединения пойдут через Relay. Открытые соединения сохраняют прежний маршрут до переподключения.":"Enable TCP redirection for apps that ignore the system proxy. After approval, Relay handles new TCP connections. Existing connections keep their route until they reconnect.",
  'Добавьте прокси':'Add a proxy',
  'Главная':'Home', 'Из буфера обмена':'Paste from clipboard', 'Ввести вручную':'Enter manually',
  'Быстрый доступ':'Quick access', 'Выберите до пяти ярлыков в нужном порядке':'Choose up to five shortcuts in order',
  'Подключение':'Connection', 'Системный прокси, приложения и автозапуск':'System proxy, apps and startup',
  'Сайты с прямым подключением':'Sites that connect directly', 'Тема, цвет и язык':'Theme, accent and language',
  'Подключение и решение проблем':'Getting started and troubleshooting', 'Справка':'Help',
  'Время работы':'Uptime', 'Подключено':'Connected', 'Вставить':'Paste',
  'В буфере нет ссылки на прокси':'No proxy link in the clipboard',
  "Открыто в текущем Firefox. Чтобы применить прокси, один раз закройте Firefox полностью и запустите через Relay.":"Opened in the current Firefox. Quit Firefox once and launch it through Relay to apply the proxy.",
  "Сайты открываются в новых вкладках вашего Firefox.":"Sites open in new tabs in your regular Firefox profile.",
  "Установите dconf для управления прокси браузера.":"Install dconf to manage the browser proxy.",
  "Не удалось применить сетевые настройки Firefox. Проверьте dconf.":"Could not set the Firefox proxy. Check dconf.",
  "Не удалось получить сертификат прокси.":"Could not fetch the proxy certificate.",
  "Отпечаток сертификата прокси не совпал.":"The proxy certificate fingerprint does not match.",
  "Прокси не ответил. Проверьте адрес, протокол и пароль.":"No proxy response. Check the address, protocol and password.",
  "Отключено":"Disconnected",
  "Подключиться":"Connect",
  "Отключиться":"Disconnect",
  "Подключение…":"Connecting…",
  "Отключение…":"Disconnecting…",
  "Прокси отключён. Нажмите «Подключиться» в Relay.":"Proxy disconnected. Choose Connect in Relay.",
  "Прокси отключён. В Telegram отключите SOCKS5 в настройках сети.":"Proxy disconnected. In Telegram, turn off SOCKS5 in network settings.",
  "Скопировать ссылку VPS":"Copy VPS link",
  "Ссылка скопирована. Она содержит пароль. Храните её в секрете.":"Link copied. It contains your password. Keep it private.",
  "Выберите закрытый ключ без расширения .pub.": "Select the private key file without the .pub extension.",
  "Выберите собственный файл закрытого ключа без ссылок.": "Select a private key file you own, without links.",
  "Не удалось ограничить права ключа. Перенесите его в ~/.ssh и задайте 0600.": "Cannot restrict key access. Move it to ~/.ssh and set permissions to 0600.",
  "Не удалось открыть ключ. Выберите доступный файл без символических ссылок.": "Cannot open the key. Choose a readable file without symlinks.",
  "На VPS не найдены OpenSSL или tar.": "The server needs OpenSSL and tar.",
  "Служба systemd недоступна для этого пользователя.": "The systemd manager is unavailable for this account.",
  "Служба Relay не запустилась. Проверьте порт и версию systemd.": "Relay did not start. Check the proxy port and systemd version.",
  "Неверный формат закрытого SSH-ключа.": "Invalid SSH private key format.",
  "SSH отклонил вход. Проверьте логин и ключ. Для ключа с парольной фразой используйте SSH-агент.": "SSH rejected the login. Check the username and key. For encrypted keys, use an SSH agent.",
  "Соединение с SSH прервано. Проверьте адрес, порт и доступность сервера.": "SSH connection failed. Check the server address, port and reachability.",
  "Установка службы на VPS завершилась с ошибкой. Проверьте права пользователя и доступность systemd.": "VPS setup failed. Check permissions and systemd availability.",
  "Проверка формата и прав SSH-ключа": "Checking SSH key format and permissions",
  "Relay ограничит доступ к выбранному закрытому ключу до 0600, если он открыт другим пользователям. Для ключа с паролем выберите SSH-агент.": "Relay restricts the selected private key to 0600 if other users have access. Use an SSH agent for encrypted keys.",
  "ИИ и соцсети через прокси, остальные сайты напрямую":"Use the proxy for AI and social sites. Connect directly elsewhere.",
  "Прокси по умолчанию для сайтов в Relay":"Use the proxy by default in Relay’s browser.",
  "Маршруты и блокировки из профиля":"Use routes and block lists from a profile.",
  "Настройки": "Settings",
  "Как пользоваться": "Help",
  "Свернуть": "Minimize",
  "Закрыть": "Close",
  "Нет подключения": "Disconnected",
  "Прокси не настроен": "No proxy yet",
  "HTTP, HTTPS или SOCKS5": "HTTP, HTTPS or SOCKS5",
  "Добавить прокси": "Add proxy",
  "Свой VPS": "My VPS",
  "Проверить подключение": "Check connection",
  "Проверить": "Check",
  "Правила": "Rules",
  "Общий профиль · GeoIP + GeoSite": "Default profile · GeoIP + GeoSite",
  "Россия и локальная сеть": "Russia and local network",
  "Напрямую по доменам и IP-адресам": "Direct by domain and IP address",
  "Игры и лаунчеры": "Games and launchers",
  "Steam, Epic Games, Lesta Games, VK Play и другие": "Steam, Epic Games, Lesta Games, VK Play and more",
  "Остальные сайты открываются через прокси.": "Other sites use the proxy.",
  "Свои исключения": "Custom exclusions",
  "Категории": "Categories",
  "Программы": "Apps",
  "В браузере": "Web",
  "Терминал": "Terminal",
  "Приложения": "Applications",
  "Запускать через прокси из обычного меню": "Route launches from the app menu through the proxy",
  "Автопрокси": "Auto proxy",
  "Адрес прокси": "Proxy address",
  "логин:пароль@сервер:порт": "user:password@host:port",
  "Показать адрес": "Show address",
  "Также можно вставить сервер:порт:логин:пароль или URL.": "You can also paste host:port:user:password or a URL.",
  "Протокол": "Protocol",
  "Проверим внешний IP через ipify. После успешной проверки данные сохранятся в личном файле без шифрования.": "Relay checks your public IP using ipify. After a successful check, credentials are saved in a private file without encryption.",
  "Удалить": "Remove",
  "Проверить и сохранить": "Check and save",
  "Как пользоваться Relay": "Using Relay",
  "1. Добавьте прокси": "1. Add your proxy",
  "Вставьте адрес провайдера и выберите протокол. Для URL с префиксом протокол определится автоматически.": "Paste the proxy address and choose a protocol. If the address includes a scheme, Relay selects it for you.",
  "2. Запустите приложение": "2. Launch an app",
  "Сначала полностью закройте уже работающий клиент. Кнопка «Открыть» запускает его через прокси один раз. Сайты открываются в обычном Firefox. При первом подключении перезапустите его через Relay.": "Quit any running instance first, including its tray icon. Open launches the app through Relay once. Sites open in your regular Firefox. Restart it through Relay once for proxy settings to apply.",
  "3. Настройте автопрокси": "3. Enable automatic routing",
  "Переключатель включает прокси для обычного ярлыка в меню или команды в новом терминале Fish. Relay можно закрыть. Чтобы отключить автопрокси, выключите переключатель и перезапустите клиент.": "Use the switch to enable proxy routing for a launcher or a command in a new Fish shell. You can close the window. To turn routing off, disable the switch and restart the app.",
  "Telegram попросит подтвердить SOCKS5. Чтобы отключить его, зайдите в настройки Telegram. Для произвольных сайтов откройте Firefox в разделе программ.": "Telegram asks you to confirm its SOCKS5 settings. To disconnect, change them in Telegram. To visit other sites, open Firefox in Apps.",
  "Проверка IP подтверждает связь с прокси. Отдельные клиенты и их расширения могут игнорировать настройки. При смене прокси перезапустите приложения.": "The IP check tests your proxy. Some clients or extensions ignore proxy settings. Restart apps when you switch proxies.",
  "Удалить прокси?": "Remove proxy?",
  "Relay отключит свои ярлыки и команды Fish, удалит локальные данные прокси, включая пароль к VPS-прокси, и остановит локальный сервер. Служба на VPS останется. Открытые приложения потеряют соединение до перезапуска.": "This removes Relay launchers, Fish functions and local credentials, including the VPS proxy password. Your remote service will keep running. Restart open apps to reconnect.",
  "Отмена": "Cancel",
  "Удалить прокси": "Remove proxy",
  "Запускать в трее при входе в систему": "Start in tray at login",
  "Российские сайты напрямую": "Connect directly to Russian sites",
  "Зоны .ru, .рф, .su и популярные сервисы": ".ru, .рф, .su and popular Russian services",
  "Маршрутизация": "Routing",
  "Все сайты, кроме исключений": "All sites except exclusions",
  "ИИ и соцсети через прокси": "Proxy AI and social apps",
  "Из файла": "From file",
  "Папка Geo": "Geo folder",
  "Недостающие базы загрузятся по HTTPS из профиля. Используйте доверенные ссылки. Настройки DNS не импортируются.": "Missing databases will be downloaded over HTTPS using links in the profile. Use trusted links only. DNS settings are not imported.",
  "Всегда через прокси": "Always use proxy",
  "Всегда напрямую": "Always connect directly",
  "Укажите домены через запятую. Поддомены включены.": "Separate domains with commas. Includes subdomains.",
  "Применить": "Apply",
  "Свой VPS / VDS": "Your VPS / VDS",
  "Для установки HTTPS-прокси нужны Linux, systemd и OpenSSL. После установки Relay закроет SSH-соединение.": "The HTTPS proxy installer requires Linux, systemd and OpenSSL. Relay disconnects SSH after installation.",
  "Адрес сервера": "Server address",
  "IP или домен": "IP or domain",
  "Порт SSH": "SSH port",
  "Пользователь": "User",
  "Логин SSH": "SSH username",
  "Порт прокси": "Proxy port",
  "Способ входа": "Sign in with",
  "Файл SSH-ключа": "SSH key file",
  "SSH-агент или стандартный ключ": "SSH agent or default key",
  "Пароль SSH": "SSH password",
  "Закрытый SSH-ключ": "Private SSH key",
  "Выбрать": "Browse",
  "Отпечаток ключа сервера": "Server fingerprint",
  "Я сверил отпечаток и разрешаю установку службы relay-ai-proxy на сервере": "I verified the fingerprint and approve installing relay-ai-proxy on this server.",
  "Подключить ранее установленный": "Reconnect existing server",
  "Проверить SSH": "Check SSH",
  "Сохранён": "Saved",
  "Проверяем соединение": "Checking connection",
  "Ошибка проверки": "Check failed",
  "Прокси работает": "Proxy connected",
  "Изменить": "Edit",
  "Сервисы в Firefox": "Websites in Firefox",
  "Команды Fish": "Fish commands",
  "Для каждого сервиса используется отдельный профиль Firefox.": "Each website opens in its own Firefox profile.",
  "Автопрокси действует в новых окнах Fish.": "Auto proxy applies to new Fish sessions.",
  "Автопрокси работает при запуске из меню приложений.": "Auto proxy applies when launching from the app menu.",
  "Нужен Firefox": "Firefox required",
  "Не установлено": "Not installed",
  "Установить": "Install",
  "Открыть": "Open",
  "Не удалось открыть страницу загрузки": "Could not open the download page",
  "Автопрокси для": "Auto proxy for",
  "Заменить прокси": "Replace proxy",
  "Дождитесь завершения проверки": "Wait for the connection check to finish",
  "Проверяем…": "Checking…",
  "Запрос к ipify…": "Contacting ipify…",
  "Прокси удалён": "Proxy removed",
  "мс": "ms",
  "Прокси подключён ·": "Connected ·",
  "Автопрокси включён.": "Auto proxy enabled.",
  "Автопрокси выключен.": "Auto proxy disabled.",
  "Откройте новый терминал Fish.": "Open a new Fish session.",
  "Перезапустите приложение из меню.": "Restart the app from the menu.",
  "Подтвердите SOCKS5 в Telegram. Для отключения откройте настройки Telegram.": "Confirm SOCKS5 in Telegram. To disconnect, open Telegram settings.",
  "Команда запуска отправлена": "Launch requested",
  "Правила применены · IP": "Rules applied · IP",
  "Связь не подтверждена": "Connection unverified",
  "Операция ещё выполняется": "An operation is still in progress",
  "Скрыть адрес": "Hide address",
  "МБ": "MB",
  "Установить и подключить": "Install and connect",
  "HTTPS-прокси подключён ·": "HTTPS proxy connected ·",
  "применены": "applied",
  "Настройки сохранены": "Settings saved",
  "·  напрямую": "·  direct",
  "·  прокси": "·  proxy",
  "·  блок": "·  blocked",
  "ИИ, Telegram, Discord, YouTube, Instagram и другие сервисы через прокси. Остальные домены напрямую.": "AI, Telegram, Discord, YouTube, Instagram and other supported sites use the proxy. Other domains connect directly.",
  "Прокси для всех адресов в запущенных через Relay приложениях, с учётом исключений.": "Route all destinations through the proxy except your exclusions.",
  "Профиль выбран": "Profile selected",
  "Профиль будет проверен перед применением": "Relay will validate the profile before applying it.",
  "Пароль SSH не сохраняется.": "Relay never saves your SSH password.",
  "Для ключа с парольной фразой выберите SSH-агент.": "Use an SSH agent for a passphrase-protected key.",
  "Используем ssh-agent или ключ OpenSSH по умолчанию.": "Uses ssh-agent or your default OpenSSH key.",
  "Сначала подтвердите отпечаток ключа SSH.": "Confirm the SSH host key fingerprint first.",
  "Выберите файл ключа.": "Choose a key file.",
  "Введите пароль SSH.": "Enter your SSH password.",
  "Сайты": "Web",
  "Адрес сайта": "Website address",
  "Открыть сайт": "Open website",
  "Проверим внешний IP через ipify. После успешной проверки данные сохранятся на телефоне в зашифрованном виде.": "Relay checks your public IP using ipify. After a successful check, the credentials are encrypted and saved on this device.",
  "Сайты через прокси": "Proxy browsing",
  "Добавьте HTTP, HTTPS или SOCKS5 прокси. Проверка внешнего IP идёт через ipify. Откройте вкладку «Сайты» и выберите сервис или введите HTTPS-адрес. Вход через некоторые аккаунты может требовать внешнего браузера.": "Add an HTTP, HTTPS or SOCKS5 proxy. Relay checks your IP using ipify. Open Web to choose a site or enter an HTTPS address. Some sign-in methods may require an external browser.",
  "Приложения Android": "Android apps",
  "«Установить» открывает страницу в Google Play. «Открыть» запускает установленный клиент с его обычной сетью. Android не передаёт настройки прокси сторонним приложениям при запуске. Для работы через Relay нажмите «Сайт».": "Install opens Google Play. Open launches the installed app using its own network settings. Android does not pass Relay’s proxy to external apps. Use Web to browse through Relay.",
  "Включите «Прокси для Telegram» и подтвердите подключение в Telegram. Для фоновой работы Relay показывает уведомление. При отключении удалите прокси также в Telegram. Звонки через UDP не поддерживаются.": "Enable Telegram proxy and confirm in Telegram. Relay uses a notification to keep the proxy running in the background. Remove it in Telegram when you disconnect. UDP calls are not supported.",
  "Конфиденциальность": "Privacy",
  "Сайты используют общее хранилище WebView этого приложения. Порт прокси доступен другим приложениям на телефоне. Системные настройки сети Relay не меняет.": "Websites share this app’s WebView storage. Other apps can reach the local proxy port. Relay leaves system network settings unchanged.",
  "Локальный сервер остановится. Данные прокси будут удалены с телефона.": "The local server will stop. The proxy credentials will be removed from this phone.",
  "Прокси для Telegram": "Telegram proxy",
  "Оставлять Relay в фоне после запуска Telegram": "Keep Relay running after opening Telegram",
  "Базы Geo загружаются по HTTPS из профиля. Используйте доверенные ссылки. Настройки DNS не импортируются.": "Geo databases download over HTTPS using profile links. Use trusted links only. DNS settings are not imported.",
  "Встроенный браузер": "Relay browser",
  "Прокси действует в браузере Relay с учётом правил.": "Relay browser uses your proxy and routing rules.",
  "«Сайт» откроется через Relay. Приложения используют свою сеть.": "Web uses Relay. Native apps use their own connection.",
  "Недоступно": "Unavailable",
  "Сайт": "Web",
  "через Relay": "via Relay",
  "Введите HTTPS-адрес": "Enter an HTTPS address",
  "Слишком большой профиль. Максимум 1 МБ.": "Profile exceeds the 1 MB limit.",
  "Неизвестная стратегия DNS в профиле.": "Unknown profile DNS strategy.",
  "Проверьте параметр GlobalProxy.": "Check GlobalProxy.",
  "В профиле нет правил Direct, Proxy или Block.": "No Direct, Proxy or Block rules in this profile.",
  "Слишком большая база Geo.": "Geo database too large.",
  ". Проверьте сеть или выберите папку с базами.": ". Check your connection or choose a Geo folder.",
  "Неподдерживаемое регулярное выражение или IP.": "Unsupported regular expression or IP.",
  "Не удалось скачать": "Could not download",
  "Проверка": "Checking",
  "База должна быть доступна по HTTPS.": "Use an HTTPS database link.",
  "Локальные адреса в ссылках на базы не поддерживаются.": "Local database URLs are not supported.",
  ". Не все группы найдены в базе.": ". Some groups are missing from the database.",
  "Некорректная запись в профиле.": "Invalid profile entry.",
  "Ошибка": "Error",
  "Неизвестный тип доменного правила. Внешние файлы недоступны.": "Unsupported domain rule type. External files cannot be loaded.",
  "Загрузка": "Downloading",
  ". Выберите папку с файлами Geo.": ". Select a folder containing Geo databases.",
  "Проверьте IP и подсети профиля.": "Check IP ranges in the profile.",
  "База загружена не полностью.": "Incomplete download.",
  "Нет подходящей базы": "No matching database",
  "База больше 100 МБ.": "Database exceeds 100 MB.",
  "Не получен ключ SSH. Проверьте адрес и порт.": "SSH host key unavailable. Check the address and port.",
  "Проверка SSH и архитектуры сервера": "Checking SSH and server architecture",
  "Установка службы HTTPS на VPS": "Installing the HTTPS service on your VPS",
  "SSH отключён. Проверяем HTTPS-прокси": "SSH disconnected. Checking the HTTPS proxy",
  "Укажите IPv4 или имя сервера и логин SSH.": "Enter an IPv4 address or host name and SSH user.",
  "Укажите порт SSH от 1 до 65535.": "Enter an SSH port between 1 and 65535.",
  "Relay уже установлен на сервере. Используйте сохранённое подключение.": "Relay is already installed on this server. Use the saved connection.",
  "Ошибка SSH. Проверьте вход, доступность systemd и OpenSSL. Для защищённого ключа используйте ssh-agent.": "SSH failed. Check your login, systemd and OpenSSL. Use ssh-agent for encrypted keys.",
  "Подтвердите установку HTTPS-прокси на VPS.": "Confirm installation of the HTTPS proxy.",
  "Выберите свободный порт от 1024 до 65535, отличный от SSH.": "Choose an unused port between 1024 and 65535, different from SSH.",
  "Ключ сервера изменился. Повторно сверьте отпечаток с данными VPS.": "Server key changed. Verify the fingerprint again.",
  "Поддерживается Linux x86-64 или ARM64 с systemd.": "Requires Linux x86-64 or ARM64 with systemd.",
  "Сервер SSH не ответил вовремя.": "SSH connection timed out.",
  "Недопустимый пароль.": "Invalid password.",
  "Выберите файл закрытого ключа.": "Choose a private key file.",
  "Открыть Relay": "Open Relay",
  "Запустить прокси": "Start proxy",
  "Остановить прокси и выйти": "Stop proxy and quit",
  "Нет ответа от ipify. Проверьте тип прокси, адрес, логин и пароль.": "No response from ipify. Check the protocol, address and credentials.",
  "Неизвестная программа.": "Unknown app.",
  "Ярлык автозапуска уже занят.": "Autostart entry already exists.",
  "Вставьте адрес и порт прокси.": "Enter a proxy host and port.",
  "Поддерживаются HTTP, HTTPS и SOCKS5.": "Supported protocols are HTTP, HTTPS and SOCKS5.",
  "Адрес совпадает с локальным портом Relay.": "The address matches the Relay local port.",
  "Не удалось запустить прокси. Проверьте конфигурацию и локальный порт.": "Cannot start the proxy. Check the configuration and port.",
  "Сначала добавьте прокси.": "Add a proxy first.",
  "Приложение не установлено.": "App not installed.",
  "Приложение не найдено.": "App not found.",
  "Приложение уже запущено. Полностью закройте его, включая трей, и откройте снова.": "Already running. Quit the app, including its tray icon, and reopen it.",
  "Программа завершилась с ошибкой. Проверьте её установку.": "The app quit unexpectedly. Check its installation.",
  "Укажите домены без протокола и пути, через пробел или запятую.": "Enter domains without schemes or paths, separated by spaces or commas.",
  "Проверьте адрес, порт (1–65535) и данные входа.": "Check the address, port (1–65535) and credentials.",
  "Сетевой модуль не установлен.": "Network component missing.",
  ". Используйте кнопку открытия.": ". Use Open instead.",
  "Нестандартный ярлык. Используйте кнопку открытия.": "Unsupported launcher. Use Open instead.",
  "Не найден терминал. Включите переключатель и запустите команду в Fish.": "No terminal found. Enable the switch and launch the command in Fish.",
  "Нет сохранённого сервера.": "No server saved.",
  "Ошибка запуска или доступа к файлу. Проверьте зависимости и права.": "Launch or file access error. Check dependencies and permissions.",
  "Проверьте доменное имя.": "Check the domain name.",
  "Не удалось прочитать": "Could not read",
  "Локальный прокси занят. Повторите через несколько секунд.": "Local proxy is busy. Try again shortly.",
  "Уже есть пользовательский файл": "A user file already exists",
  "Использование: relay.py run <программа>": "Usage: relay.py run <app>",
  "Неизвестное действие.": "Unknown action.",
  "Язык": "Language",
  "Тема": "Theme",
  "Светлая": "Light",
  "Тёмная": "Dark",
  "При запуске": "Startup",
  "Папка с GeoIP и GeoSite": "GeoIP and GeoSite folder",
  "Выберите файл": "Select a file",
  "Не удалось запустить Relay. Проверьте Python и relay-net.": "Cannot start Relay. Check Python and relay-net.",
  "Приложения Linux": "Linux apps",
  "При включённом системном прокси браузер, терминал и совместимые приложения работают через Relay.": "With system proxy enabled, your browser, terminal and compatible apps route through Relay.",
  "При включённом системном прокси браузер и совместимые приложения работают через Relay.": "With system proxy enabled, your browser and compatible apps route through Relay.",
  "Сайты открываются в Firefox или системном браузере через локальный прокси.": "Sites open in Firefox or your default browser via the local proxy.",
  "Где использовать": "Where to use",
  "Системный прокси": "System proxy",
  "Браузер и совместимые приложения": "Browser and compatible apps",
  "Передавать SOCKS5 при открытии": "Pass SOCKS5 when opening",
  "Обход RTC для голосовых каналов (UDP)": "UDP bypass for voice channels",
  "Требуется zapret (nfqws) и nftables": "Requires zapret (nfqws) and nftables",
  "Запускать при входе в систему": "Start at login",
  "В фоне в системном трее": "In the background in system tray",
  "Локальный адрес": "Local address",
  "Формат ссылки": "Link format",
  "Копировать": "Copy",
  "Сохранить": "Save",
  "Ссылка сохранена в файл.": "Link saved to file.",
  "Для новой Relay. В ссылке есть пароль.": "For Relay 1.1+. Contains your password.",
  "Для старых версий. В ссылке есть пароль.": "For older versions. Contains your password.",
  "Прокси": "Proxy",
  "Вид": "Appearance",
  "Оформление": "Appearance",
  "Подключения": "Connections",
  "Цвет акцента": "Accent color",
  "Маршрутизация": "Routing mode",
  "Правила ниже имеют приоритет": "Rules below take priority",
  "Импорт списков и исключений": "Import lists and exclusions",
  "Применить изменения": "Apply changes",
  "Какие сайты идут через прокси": "Which sites use the proxy",
  "Исключения и свои домены": "Exclusions and custom domains",
  "Прокси для всех адресов через Relay, с учётом исключений.": "Route all destinations through Relay except your exclusions.",
  "Поддерживаются relay://v1/…, URL и сервер:порт:логин:пароль.": "Supports relay://v1/…, URL and host:port:user:password.",
  "Проверим внешний IP через ipify. После успешной проверки данные сохранятся в личном файле.": "Relay checks your public IP via ipify and saves credentials in a private local file.",
  "При подключении Relay включает системный прокси (GNOME/GTK, KDE и systemd) без изменения ваших ярлыков. При отключении или выходе прежние настройки аккуратно восстанавливаются.": "When connected, Relay enables the system proxy (GNOME/GTK, KDE and systemd) without touching app launchers. Previous settings are safely restored on disconnect or exit.",
  "Приложения и сайты": "Apps and sites",
  "Нажмите «Открыть» для запуска приложения или сайта через локальный прокси. Во вкладке «Сайты» можно ввести любой адрес вручную. Закрытие окна оставляет прокси и значок в трее.": "Click Open to launch an app or site through the local proxy. In Sites, you can also enter any URL manually. Closing the window keeps the proxy and tray icon running.",
  "Telegram и Discord Voice": "Telegram and Discord Voice",
  "Telegram получает ссылку локального SOCKS5 при открытии — отключите его в настройках Telegram после остановки Relay. Для голосовых каналов Discord доступен опциональный обход через zapret (nfqws).": "Telegram receives the local SOCKS5 link when opened — disable it in Telegram settings after stopping Relay. Optional UDP bypass via zapret (nfqws) is available for Discord Voice.",
  "Relay восстановит системные настройки прокси, удалит локальные данные подключения, включая пароль к VPS-прокси, и остановит локальный сервер. Служба на VPS останется.": "Relay will restore your system proxy settings, remove local credentials (including the VPS password), and stop the local proxy. Your remote VPS service will keep running.",
  "Введите корректный адрес сайта (https://…).": "Enter a valid website address (https://…).",
  "Поддерживаются только адреса http:// и https://.": "Only http:// and https:// URLs are supported.",
  "Браузер не найден. Установите Firefox.": "No browser found. Install Firefox.",
  "Терминал не найден.": "No terminal emulator found.",
  "Для Discord Voice установите zapret (nfqws) и nftables.": "Install zapret (nfqws) and nftables for Discord Voice.",
  "Скрипт Discord Voice не найден.": "Discord Voice script not found.",
  "Нужен polkit (pkexec) для управления Discord Voice.": "Polkit (pkexec) is required to toggle Discord Voice.",
  "Не удалось переключить Discord Voice. Проверьте права и nfqws.": "Failed to toggle Discord Voice. Check permissions and nfqws.",
  "Приложение уже запущено. При выключенном системном прокси перезапустите его через Relay.": "App is already running. With system proxy disabled, restart it from Relay.",
  "Назад": "Back"
}
const html=document.documentElement
html.lang=localStorage.getItem('language') || (navigator.language.startsWith('ru')?'ru':'en')
html.dataset.theme=localStorage.getItem('theme')==='light'?'light':'dark'
function t(value){
 if(html.lang==='ru'||typeof value!=='string')return value
 const str=value.trim()
 return Object.hasOwn(english,str)?value.replace(str,english[str]):value
}
function message(value){
 if(html.lang==='ru'||!value)return value
 if(english[value])return english[value]
 return value.replace(/Не удалось скачать|Проверка SSH и архитектуры сервера|Проверка|Загрузка|Ошибка|Не удалось прочитать|Нет подходящей базы|Уже есть пользовательский файл/g,t)
}
const labels=[]
document.addEventListener('DOMContentLoaded',()=>{
 const walker=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT)
 while(walker.nextNode()){
   const node=walker.currentNode,text=node.data
   if(english[text.trim()])labels.push(()=>node.data=t(text))
 }
 document.querySelectorAll('[title],[aria-label],[placeholder]').forEach(node=>{
   for(const attr of ['title','aria-label','placeholder']){
     const original=node.getAttribute(attr)
     if(original&&english[original])labels.push(()=>node.setAttribute(attr,t(original)))
   }
 })
 const accents = [
   ['blue', 'Синий', 'Blue', '#aabcf1', '#245bc1'],
   ['mint', 'Мята', 'Mint', '#63dfbe', '#00755e'],
   ['lavender', 'Лаванда', 'Lavender', '#c1a8ff', '#7341bd'],
   ['rose', 'Роза', 'Rose', '#ffa7c4', '#b32e68'],
   ['amber', 'Янтарь', 'Amber', '#ffc477', '#974d07'],
   ['teal', 'Бирюза', 'Teal', '#72dbf7', '#006d87']
 ]
 const swatches = document.querySelector('#swatches')
 const paintAccent = () => {
   const current = accents.find(a => a[0] === localStorage.getItem('accent')) || accents[0]
   const lang = html.lang === 'ru' ? 1 : 2
   html.style.setProperty('--accent-night', current[3])
   html.style.setProperty('--accent-day', current[4])
   document.querySelector('#accentName').textContent = current[lang]
   accents.forEach((value,i) => {
     const chip = swatches.children[i]
     chip.setAttribute('aria-pressed', String(current === value))
     chip.setAttribute('aria-label', value[lang])
     chip.title = value[lang]
   })
 }
 for (const [id,,,night,day] of accents) {
   const button = document.createElement('button')
   button.type = 'button'
   button.dataset.accent = id
   button.style.setProperty('--night',night)
   button.style.setProperty('--day',day)
   button.onclick = () => { localStorage.setItem('accent',id); paintAccent() }
   swatches.append(button)
 }
 const apply=()=>{
   paintAccent()
   labels.forEach(fn=>fn())
   document.querySelectorAll('[data-language]').forEach(el=>el.setAttribute('aria-pressed',el.dataset.language===html.lang))
   document.querySelectorAll('[data-look]').forEach(el=>el.setAttribute('aria-pressed',el.dataset.look===html.dataset.theme))
   window.Native?.appearance(html.dataset.theme==='light')
   window.relay.language?.(html.lang)
 }
 apply()
 let changing=false
 document.querySelectorAll('[data-language],[data-look]').forEach(btn=>{
   btn.onclick=()=>{
     if(btn.dataset.language){
       if(btn.dataset.language===html.lang)return
       html.lang=btn.dataset.language
       localStorage.setItem('language',html.lang)
       apply()
       update();render();refreshTitle()
       return
     }
     if(changing||html.dataset.theme===btn.dataset.look)return
     const change=()=>{
       html.dataset.theme=btn.dataset.look
       localStorage.setItem('theme',html.dataset.theme)
       document.querySelectorAll('[data-look]').forEach(el=>el.setAttribute('aria-pressed',el.dataset.look===html.dataset.theme))
       window.Native?.appearance(html.dataset.theme==='light')
     }
     if(matchMedia('(prefers-reduced-motion: reduce)').matches)return change()
     if(document.startViewTransition){
       changing=true
       html.classList.add('changing-theme')
       document.startViewTransition(change).finished.finally(()=>{
         html.classList.remove('changing-theme')
         changing=false
       })
     }else{
       html.classList.add('theme-fallback')
       change()
       setTimeout(()=>html.classList.remove('theme-fallback'),300)
     }
   }
 })
})
