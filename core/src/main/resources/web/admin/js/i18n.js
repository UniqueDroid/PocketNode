// German and English texts, number and time formats. German when the browser language starts with "de".
// Dictionary format (checked by WebAssetsTest): one 'key': 'text', entry per line, {name} placeholders.

const STRINGS = {
  de: {
    'nav.menu': 'Hauptmenü',
    'nav.overview': 'Übersicht',
    'nav.chat': 'Chat',
    'nav.models': 'Modelle',
    'nav.keys': 'API-Schlüssel',
    'nav.settings': 'Einstellungen',
    'nav.optimize': 'Optimierung',
    'nav.log': 'Log',
    'nav.logout': 'Abmelden',
    'common.version': 'v{version}',
    'common.copy': 'Kopieren',
    'common.copied': 'Kopiert.',
    'common.copy_failed': 'Kopieren ging nicht – bitte von Hand markieren.',
    'code.copied': 'Kopiert',
    'code.copy_language': 'Kopieren: {lang}-Code',
    'code.copy_number': 'Kopieren: Codeblock {n}',
    'common.cancel': 'Abbrechen',
    'common.close': 'Schließen',
    'common.confirm': 'Bestätigen',
    'common.save': 'Speichern',
    'common.done': 'Fertig',
    'common.actions': 'Aktionen',
    'common.loading': 'Lädt …',
    'conn.lost': 'Keine Verbindung zum Server. Neuer Versuch läuft …',
    'restart.running': 'Server startet neu …',
    'restart.new_address_label': 'Neue Adresse:',
    'restart.moving': 'Wechsle in {seconds} s zur neuen Adresse …',
    'restart.port_failed': 'Port {port} konnte nicht übernommen werden. Der Server läuft unter der bisherigen Adresse weiter.',
    'restart.done': 'Server neu gestartet.',
    'restart.timeout': 'Der Server antwortet nicht. Sieh in der App nach oder öffne die Adresse von Hand:',
    'login.title': 'Verwaltung',
    'login.password': 'Admin-Passwort',
    'login.submit': 'Anmelden',
    'login.note': 'Unverschlüsselte Verbindung. Von unterwegs nur über Tailscale öffnen. Das Passwort legst du in der App unter Einstellungen fest.',
    'login.no_password': 'Lege zuerst in der App ein Admin-Passwort fest.',
    'login.empty': 'Gib das Passwort ein.',
    'login.wrong': 'Falsches Passwort.',
    'login.locked': 'Zu viele Fehlversuche. Nächster Versuch in {seconds} s.',
    'login.locked_minutes': 'Zu viele Fehlversuche. Nächster Versuch in {minutes} Min.',
    'status.running': 'Server läuft',
    'status.stopped': 'Server gestoppt',
    'status.too_hot': 'Gerät zu heiß',
    'overview.loaded_model': 'Geladenes Modell',
    'overview.switch_model': 'Modell wechseln',
    'overview.no_model': 'Kein Modell geladen',
    'overview.loading': 'Lädt {model} …',
    'overview.still_loaded': 'Bisher geladen: {model}',
    'overview.speed': '{value} Token/s',
    'overview.context': 'Kontext {tokens} Token',
    'overview.context_fixed': 'fest im Modell',
    'overview.memory_label': 'Speicher App + Modell',
    'overview.memory_used': 'Speicher App + Modell {used}',
    'overview.memory_free': '{free} frei',
    'overview.load_label': 'Ladefortschritt',
    'overview.no_address': 'Keine WLAN- oder Tailscale-Adresse gefunden',
    'overview.auth_off': 'Achtung: Authentifizierung ist aus. Jeder in deinem Netz kann /v1 ohne Schlüssel nutzen.',
    'overview.too_hot': 'Gerät zu heiß (Thermik {level}). Neue Anfragen werden abgelehnt, bis es abgekühlt ist.',
    'overview.figures': 'Kennzahlen',
    'overview.queue': 'Warteschlange',
    'overview.running_one': '1 Anfrage läuft',
    'overview.running_none': 'Keine Anfrage läuft',
    'overview.battery': 'Akku',
    'overview.celsius': '{value} °C',
    'overview.thermal': 'Thermik {level}',
    'overview.requests_today': 'Anfragen heute',
    'overview.keys_active': 'Aktive Schlüssel: {count}',
    'overview.reuse': 'Gespräch weiterverwendet',
    'overview.reuse_of': 'der Folgeanfragen',
    'overview.option_loaded': '{model} (geladen)',
    'overview.recent': 'Letzte Anfragen',
    'overview.no_requests': 'Noch keine Anfragen.',
    'overview.col_time': 'Zeit',
    'overview.col_key': 'Schlüssel',
    'overview.col_model': 'Modell',
    'overview.col_tokens': 'Token',
    'overview.col_duration': 'Dauer',
    'overview.col_result': 'Ergebnis',
    'overview.tokens_split': '{prompt} gelesen · {completion} geschrieben',
    'overview.reused': 'weiterverwendet',
    'models.lead': 'Modelle importierst oder lädst du in der App herunter. Hier lädst und entlädst du sie.',
    'models.empty': 'Noch keine Modelle. Importiere in der App eine .litertlm-Datei oder lege dort einen Modellordner fest.',
    'models.none': 'Keine Modelle',
    'models.load': 'Laden',
    'models.load_anyway': 'Trotzdem laden',
    'models.load_anyway_hint': 'Kann fehlschlagen, wenn der Speicher wirklich nicht reicht.',
    'models.unload': 'Entladen',
    'models.loaded': 'geladen',
    'models.loading': 'lädt …',
    'models.profiled': 'gemessen',
    'models.not_profiled': 'nicht gemessen',
    'models.vision': 'Bilder',
    'models.vision_title': 'Dieses Modell kann Bilder lesen.',
    'models.col_name': 'Name',
    'models.col_size': 'Größe',
    'models.col_source': 'Quelle',
    'models.col_profile': 'Profil',
    'models.col_state': 'Status',
    'source.imported': 'importiert',
    'source.folder': 'aus Ordner',
    'keys.lead': 'Jeder Client bekommt seinen eigenen Schlüssel. Sperrst du einen, laufen die anderen weiter.',
    'keys.auth_off': 'Die Authentifizierung ist aus: /v1 nimmt gerade jede Anfrage an, auch ohne Schlüssel.',
    'keys.new': 'Neuer Schlüssel',
    'keys.create': 'Anlegen',
    'keys.name': 'Name',
    'keys.name_hint': 'Am besten der Client, der ihn benutzt, etwa „Open WebUI“ oder „Home Assistant“. 1 bis 40 Zeichen.',
    'keys.name_length': 'Der Name muss 1 bis 40 Zeichen lang sein.',
    'keys.name_taken': 'Einen Schlüssel mit diesem Namen gibt es schon.',
    'keys.created': 'Schlüssel „{name}“ angelegt',
    'keys.copy_now': 'Jetzt kopieren: Er wird nur dieses eine Mal angezeigt.',
    'keys.rename': 'Umbenennen',
    'keys.rename_title': '„{name}“ umbenennen',
    'keys.block': 'Sperren',
    'keys.unblock': 'Freigeben',
    'keys.blocked_done': '„{name}“ gesperrt.',
    'keys.unblocked_done': '„{name}“ freigegeben.',
    'keys.delete': 'Löschen',
    'keys.delete_title': 'Schlüssel „{name}“ löschen?',
    'keys.delete_text': 'Clients mit diesem Schlüssel werden danach abgewiesen (401). Das lässt sich nicht rückgängig machen.',
    'keys.deleted': 'Schlüssel „{name}“ gelöscht.',
    'keys.empty': 'Noch keine Schlüssel. Lege für jeden Client einen eigenen an.',
    'keys.footnote': 'Gespeichert wird nur ein Fingerabdruck des Schlüssels und sein Anfang zum Wiedererkennen.',
    'keys.col_name': 'Name',
    'keys.col_key': 'Schlüssel',
    'keys.col_last_used': 'Zuletzt benutzt',
    'keys.col_requests': 'Anfragen',
    'keys.col_status': 'Status',
    'keys.never': 'noch nie',
    'keys.active': 'aktiv',
    'keys.blocked': 'gesperrt',
    'settings.restart_hint': 'Änderungen starten einen laufenden Server neu.',
    'settings.app_only': 'Modellordner, Servermodus und Admin-Passwort stellst du in der App ein.',
    'settings.port': 'Port',
    'settings.port_hint': '1024 bis 65535. Nach einer Änderung zieht diese Seite auf die neue Adresse um.',
    'settings.port_invalid': 'Der Port muss zwischen 1024 und 65535 liegen',
    'settings.accelerator': 'Beschleuniger',
    'settings.acc_auto': 'Automatisch (Geräteprofil)',
    'settings.acc_gpu': 'GPU',
    'settings.acc_cpu': 'CPU',
    'settings.auto_switch': 'Modell bei Anfrage wechseln',
    'settings.cors': 'Browser-Clients erlauben (CORS)',
    'settings.autostart': 'Nach Neustart starten (wenn er lief)',
    'settings.conversation_reuse': 'Gespräch weiterverwenden',
    'settings.conversation_reuse_hint': 'Hält das letzte Gespräch im Speicher, damit Folgenachrichten nicht den ganzen Verlauf neu lesen. Ausschalten, wenn ein Modell sich seltsam verhält.',
    'settings.internet_access': 'Internetzugriff',
    'settings.internet_access_hint': 'Erlaubt PocketNode, Bilder von Links herunterzuladen. Später auch für Websuche.',
    'settings.idle_unload': 'Modell im Leerlauf entladen',
    'settings.idle_off': 'Nie',
    'settings.idle_minutes': '{minutes} Min.',
    'settings.context': 'Kontextgröße',
    'settings.context_tokens': '{tokens} Token',
    'settings.context_hint': 'Gilt ab dem nächsten Laden eines Modells. Mehr Kontext braucht mehr Speicher. Modelle mit fester Größe behalten ihren Wert.',
    'settings.auth_off': 'Authentifizierung abschalten',
    'settings.auth_off_text': 'Dann kann jeder in deinem Netz den Server nutzen. Nur in einem vertrauenswürdigen Netz.',
    'settings.restart': 'Server neu starten',
    'settings.restart_title': 'Server neu starten?',
    'settings.restart_text': 'Laufende Anfragen brechen ab. Die Seite verbindet sich danach von selbst wieder.',
    'settings.unchanged': 'Nichts geändert.',
    'settings.saved': 'Gespeichert.',
    'opt.title': 'Engine-Optimierung',
    'opt.hint': 'Misst GPU, NPU und CPU-Threads mit dem installierten Modell und wählt die Einstellung, die eine typische Anfrage (1500 Token rein, 300 raus) am schnellsten beantwortet. Der Gewinner wird danach mit zwei Arten von spekulativem Decoding und auf der CPU mit YNNPACK probiert; eine Option bleibt nur, wenn sie mindestens 5 Prozent schneller ist.',
    'opt.pause_warning': 'Während der Messung nimmt der Server keine Anfragen an. Sie dauert einige Minuten.',
    'opt.model': 'Modell',
    'opt.model_measured': '{model} (gemessen)',
    'opt.start': 'Optimierung starten',
    'opt.not_started': 'Nicht gestartet: Eine Messung läuft schon oder es gibt kein Modell.',
    'opt.progress_label': 'Fortschritt der Messung',
    'opt.starting': 'Startet …',
    'opt.running': 'Kandidat {index} von {total}: {candidate}',
    'opt.result': 'Letzte Messung',
    'opt.no_result': 'Noch keine Messung.',
    'opt.measured': '{model} · gemessen am {date}',
    'opt.candidate_cpu': 'CPU · Threads: {threads}',
    'opt.candidate_speculative': 'spekulatives Decoding',
    'opt.candidate_speculative_adaptive': 'adaptives spekulatives Decoding',
    'opt.with_option': '{label} + {option}',
    'opt.row_title': '{candidate} · {outcome}',
    'opt.outcome_ok': 'OK',
    'opt.outcome_failed': 'fehlgeschlagen',
    'opt.outcome_oom': 'zu wenig Speicher',
    'opt.outcome_unavailable': 'nicht verfügbar',
    'opt.metric_load': 'Laden {value} s',
    'opt.metric_prefill': 'Lesen {value} tok/s',
    'opt.metric_decode': 'Schreiben {value} tok/s',
    'opt.metric_memory': '{value} MB',
    'opt.metric_typical': 'typische Anfrage {value} s',
    'opt.error_gpu_unavailable': 'keine OpenCL-Bibliothek gefunden',
    'opt.error_npu_libraries_missing': 'keine NPU-Bibliotheken hinzugefügt',
    'opt.error_too_few_tokens': 'zu wenige Token für eine Messung',
    'opt.error_too_few_tokens_count': 'zu wenige Token für eine Messung (erzeugt: {tokens})',
    'opt.error_insufficient_memory': '{required} MiB nötig, {free} MiB frei',
    'opt.winner_cpu': 'Gewinner: CPU, Threads: {threads}, Speicherfaktor {factor}',
    'opt.winner_other': 'Gewinner: {accelerator}, Speicherfaktor {factor}',
    'opt.winner_speculative_on': 'Spekulatives Decoding an',
    'opt.winner_speculative_adaptive': 'Spekulatives Decoding an (adaptiv)',
    'opt.winner_ynnpack_on': 'YNNPACK an',
    'opt.options_not_tested': 'Engine-Optionen nicht getestet – Gerät zu warm. Später erneut messen, um sie zu probieren.',
    'log.filter': 'Stufe',
    'log.filter_all': 'Alle Einträge',
    'log.filter_warn': 'Warnungen und Fehler',
    'log.filter_error': 'Nur Fehler',
    'log.copy_all': 'Alles kopieren',
    'log.empty': 'Noch keine Einträge.',
    'level.info': 'Info',
    'level.warn': 'Warnung',
    'level.error': 'Fehler',
    'chat.new': 'Neuer Chat',
    'chat.list': 'Chats',
    'chat.browser_only': 'Chats bleiben nur in diesem Browser gespeichert.',
    'chat.not_saved': 'Chats werden nicht gespeichert: Der Browser lässt nicht in den lokalen Speicher schreiben (gesperrt oder voll). Änderungen sind nach dem Neuladen weg.',
    'chat.save_failed': 'Chat nicht gespeichert: Der Browser lässt nicht speichern (Speicher voll oder gesperrt). Lösche alte Chats.',
    'chat.not_answered': 'nicht beantwortet',
    'chat.resend': 'Erneut senden',
    'chat.untitled': 'Neuer Chat',
    'chat.rename': 'Umbenennen',
    'chat.rename_title': 'Chat umbenennen',
    'chat.title_label': 'Titel',
    'chat.delete': 'Löschen',
    'chat.delete_title': 'Chat „{title}“ löschen?',
    'chat.delete_text': 'Der Verlauf wird aus diesem Browser gelöscht. Das lässt sich nicht rückgängig machen.',
    'chat.model': 'Modell',
    'chat.model_missing': '{model} (nicht installiert)',
    'chat.system': 'Systemanweisung',
    'chat.system_title': 'Systemanweisung',
    'chat.system_hint': 'Gilt nur für diesen Chat und geht mit jeder Nachricht an das Modell. Leer lassen für keine.',
    'chat.system_line': 'Systemanweisung: {text}',
    'chat.history': 'Verlauf',
    'chat.empty': 'Schreib eine Nachricht, um ein Modell zu testen. Text-, Code- und PDF-Dateien kannst du anhängen, Bilder auch, wenn das Modell sie lesen kann.',
    'chat.message': 'Nachricht',
    'chat.placeholder_model': 'Nachricht an {model}',
    'chat.hint': 'Enter sendet, Umschalt+Enter macht eine neue Zeile. Bis zu {max} Dateien mit je höchstens {mb} MB.',
    'chat.send': 'Senden',
    'chat.stop': 'Stopp',
    'chat.attach': 'Datei anhängen',
    'chat.attachments': 'Anhänge',
    'chat.remove_file': '{name} entfernen',
    'chat.reading': 'wird gelesen …',
    'chat.tokens_estimate': '≈ {tokens} Token',
    'chat.too_many_files': 'Höchstens {max} Dateien pro Nachricht.',
    'chat.file_too_large': '{name} ist größer als {mb} MB.',
    'chat.file_unsupported': '{name}: Nur Text-, Code- und PDF-Dateien lassen sich anhängen.',
    'chat.file_not_text': '{name} ist keine Textdatei.',
    'chat.file_no_text_layer': '{name} hat keine Textebene (eingescannt?). Texterkennung gibt es nicht.',
    'chat.file_locked': '{name} ist passwortgeschützt.',
    'chat.file_unreadable': '{name} ließ sich nicht lesen.',
    'chat.context_title': 'Sehr lange Eingabe',
    'chat.context_text': 'Verlauf und Anhänge haben zusammen etwa {tokens} Token, das Modell fasst {context} Token. Die Antwort kann fehlschlagen oder den Anfang nicht mehr kennen.',
    'chat.context_text_unknown': 'Verlauf und Anhänge haben zusammen etwa {tokens} Token. Das ist viel für ein Modell auf dem Handy: Die Antwort kann lange dauern oder fehlschlagen.',
    'chat.send_anyway': 'Trotzdem senden',
    'chat.running': 'Antwort läuft …',
    'chat.loading_model': 'Lädt {model} …',
    'chat.stopped': 'abgebrochen',
    'chat.stats_tokens': '{tokens} Token',
    'chat.stats_speed': '{value} Token/s',
    'chat.stats_reused': 'Gespräch weiterverwendet',
    'chat.add_image': 'Bild hinzufügen',
    'chat.image': 'Bild',
    'chat.image_n': 'Bild {n}',
    'chat.image_enlarge': 'Bild {n} groß anzeigen',
    'chat.image_gone': 'Bild nicht mehr in diesem Browser',
    'chat.image_hint': 'Bilder: höchstens {max} pro Anfrage – Bilder aus dem bisherigen Chat zählen mit. Einfügen und Hineinziehen geht auch.',
    'chat.image_missing': 'Ein Bild aus diesem Chat ist in diesem Browser nicht mehr gespeichert. Starte einen neuen Chat.',
    'chat.image_too_large': '{name} ist auch verkleinert größer als 10 MB.',
    'chat.image_unreadable': '{name} ließ sich nicht als Bild lesen.',
    'chat.image_unsupported': '{name}: Nur JPEG, PNG, WebP und GIF.',
    'chat.images_not_saved': 'Bilder werden nicht gespeichert: Der Browser erlaubt keine IndexedDB (gesperrt oder voll). Sie lassen sich in dieser Sitzung senden, sind nach dem Neuladen aber weg.',
    'chat.no_vision': '{model} kann keine Bilder lesen. Wähle ein Modell mit „Bilder“ oder entferne die Bilder.',
    'chat.no_vision_short': '{model} kann keine Bilder lesen.',
    'chat.history_images_no_vision': 'Dieser Chat enthält Bilder, {model} kann keine Bilder lesen. Wähle ein Modell mit „Bilder“ oder starte einen neuen Chat.',
    'chat.option_vision': '{model} · Bilder',
    'chat.too_many_images_message': 'Höchstens {max} Bilder pro Nachricht.',
    'chat.too_many_images_title': 'Zu viele Bilder',
    'chat.not_sent_changed': 'Nicht gesendet: Der Chat wurde in einem anderen Tab geändert. Sende die Nachricht noch einmal.',
    'chat.too_many_images_text': 'Eine Anfrage darf höchstens {max} Bilder enthalten. Der bisherige Verlauf geht jedes Mal mit, er hat schon {history} Bilder – mit dieser Nachricht wären es {total}. Schicke die Bilder in einem neuen Chat oder entferne welche.',
    'thermal.none': 'normal',
    'thermal.light': 'leicht',
    'thermal.moderate': 'mäßig',
    'thermal.severe': 'hoch',
    'thermal.critical': 'kritisch',
    'thermal.emergency': 'Notfall',
    'thermal.shutdown': 'Abschaltung',
    'profile.measured': 'Profil „gemessen“',
    'profile.bundled': 'Profil „mitgeliefert“',
    'profile.none': 'kein Profil',
    'profile.optimizing': 'Optimierung läuft',
    'caller.web_chat': 'Web-Chat',
    'caller.app_test': 'App-Testchat',
    'caller.open': 'ohne Schlüssel',
    'caller.unknown_key': 'unbekannter Schlüssel',
    'outcome.ok': 'OK',
    'outcome.error': 'Fehler',
    'outcome.cancelled': 'abgebrochen',
    'error.network': 'Keine Verbindung zum Server.',
    'error.not_signed_in': 'Bitte melde dich an.',
    'error.csrf': 'Anfrage abgelehnt. Lade die Seite neu.',
    'error.queue_full': 'Die Warteschlange ist voll',
    'error.too_hot': 'Das Gerät ist zu heiß',
    'error.optimizing': 'Die Engine wird gerade für dieses Gerät optimiert',
    'error.no_model': 'Es ist kein Modell geladen und keines installiert',
    'error.model_not_found': 'Dieses Modell ist nicht installiert.',
    'error.model_load_failed': 'Das Modell ließ sich nicht laden. Einzelheiten stehen im Log.',
    'error.insufficient_memory': 'Nicht genug freier Speicher für dieses Modell.',
    'error.insufficient_memory_detail': 'Nicht genug freier Speicher für „{model}“: {required} MB nötig, {free} MB frei',
    'error.unavailable': 'Gerade nicht verfügbar. Versuch es gleich noch einmal.',
    'error.key_not_found': 'Diesen Schlüssel gibt es nicht mehr.',
    'error.invalid_settings': 'Ungültige Einstellung. Prüfe die Werte.',
    'error.port_in_use': 'Port {port} ist belegt – Einstellung nicht übernommen.',
    'error.keys_unreadable': 'Die gespeicherte Schlüsselliste ist nicht lesbar, Schlüssel lassen sich daher nicht ändern. Bleibt das nach einem Neustart der App so, hilft nur das Löschen der App-Daten: Es setzt die Schlüssel zurück, löscht aber auch Admin-Passwort, Einstellungen und importierte Modelle.',
    'error.internal': 'Interner Fehler. Einzelheiten stehen im Log.',
    'error.model_not_loaded': 'Das Modell ist nicht geladen und das automatische Umschalten ist ausgeschaltet.',
    'error.sign_in_locked': 'Zu viele Fehlversuche. Versuch es später noch einmal.',
    'error.context_length': 'Die Eingabe ist länger als das Kontextfenster des Modells.',
    'error.too_large': 'Die Anfrage ist zu groß.',
    'error.invalid_request': 'Die Anfrage war ungültig. Lade die Seite neu.',
    'error.not_found': 'Nicht gefunden.',
    'error.stream_incomplete': 'Die Antwort brach vorzeitig ab.',
    'error.too_many_images': 'Zu viele Bilder in der Anfrage (höchstens 4, auch aus dem Verlauf).',
    'error.image_too_large': 'Ein Bild ist größer als 10 MB.',
    'error.unsupported_image': 'Ein Bild hat ein Format, das nicht unterstützt wird (nur JPEG, PNG, WebP, GIF).',
    'error.images_not_supported': 'Dieses Modell kann keine Bilder lesen.',
    'error.internet_disabled': 'Der Internetzugriff ist ausgeschaltet: Bilder von Links werden nicht geladen.',
    'error.image_download_failed': 'Ein Bild ließ sich nicht herunterladen.',
    'error.image_not_allowed_here': 'Bilder sind nur in Nachrichten des Benutzers erlaubt.',
    'error.generic': 'Das hat nicht geklappt (HTTP {status}, {code}).',
  },
  en: {
    'nav.menu': 'Main menu',
    'nav.overview': 'Overview',
    'nav.chat': 'Chat',
    'nav.models': 'Models',
    'nav.keys': 'API keys',
    'nav.settings': 'Settings',
    'nav.optimize': 'Optimization',
    'nav.log': 'Log',
    'nav.logout': 'Sign out',
    'common.version': 'v{version}',
    'common.copy': 'Copy',
    'common.copied': 'Copied.',
    'common.copy_failed': 'Could not copy – please select the text by hand.',
    'code.copied': 'Copied',
    'code.copy_language': 'Copy: {lang} code',
    'code.copy_number': 'Copy: code block {n}',
    'common.cancel': 'Cancel',
    'common.close': 'Close',
    'common.confirm': 'Confirm',
    'common.save': 'Save',
    'common.done': 'Done',
    'common.actions': 'Actions',
    'common.loading': 'Loading …',
    'conn.lost': 'No connection to the server. Retrying …',
    'restart.running': 'Server restarting …',
    'restart.new_address_label': 'New address:',
    'restart.moving': 'Moving to the new address in {seconds} s …',
    'restart.port_failed': 'Could not switch to port {port}. The server keeps running at the old address.',
    'restart.done': 'Server restarted.',
    'restart.timeout': 'The server does not answer. Check the app or open the address yourself:',
    'login.title': 'Admin',
    'login.password': 'Admin password',
    'login.submit': 'Sign in',
    'login.note': 'Unencrypted connection. From outside your home network, open it only through Tailscale. You set the password in the app under Settings.',
    'login.no_password': 'Set an admin password in the app first.',
    'login.empty': 'Enter the password.',
    'login.wrong': 'Wrong password.',
    'login.locked': 'Too many failed attempts. Try again in {seconds} s.',
    'login.locked_minutes': 'Too many failed attempts. Try again in {minutes} min.',
    'status.running': 'Server running',
    'status.stopped': 'Server stopped',
    'status.too_hot': 'Device too hot',
    'overview.loaded_model': 'Loaded model',
    'overview.switch_model': 'Switch model',
    'overview.no_model': 'No model loaded',
    'overview.loading': 'Loading {model} …',
    'overview.still_loaded': 'Loaded until now: {model}',
    'overview.speed': '{value} tokens/s',
    'overview.context': 'context {tokens} tokens',
    'overview.context_fixed': 'fixed by the model',
    'overview.memory_label': 'Memory app + model',
    'overview.memory_used': 'Memory app + model {used}',
    'overview.memory_free': '{free} free',
    'overview.load_label': 'Load progress',
    'overview.no_address': 'No Wi-Fi or Tailscale address found',
    'overview.auth_off': 'Warning: authentication is off. Anyone on your network can use /v1 without a key.',
    'overview.too_hot': 'Device too hot (thermal {level}). New requests are rejected until it cools down.',
    'overview.figures': 'Figures',
    'overview.queue': 'Queue',
    'overview.running_one': '1 request running',
    'overview.running_none': 'No request running',
    'overview.battery': 'Battery',
    'overview.celsius': '{value} °C',
    'overview.thermal': 'Thermal {level}',
    'overview.requests_today': 'Requests today',
    'overview.keys_active': 'Active keys: {count}',
    'overview.reuse': 'Conversation reused',
    'overview.reuse_of': 'of follow-up requests',
    'overview.option_loaded': '{model} (loaded)',
    'overview.recent': 'Recent requests',
    'overview.no_requests': 'No requests yet.',
    'overview.col_time': 'Time',
    'overview.col_key': 'Key',
    'overview.col_model': 'Model',
    'overview.col_tokens': 'Tokens',
    'overview.col_duration': 'Duration',
    'overview.col_result': 'Result',
    'overview.tokens_split': '{prompt} read · {completion} written',
    'overview.reused': 'reused',
    'models.lead': 'You import or download models in the app. Here you load and unload them.',
    'models.empty': 'No models yet. Import a .litertlm file in the app or set a model folder there.',
    'models.none': 'No models',
    'models.load': 'Load',
    'models.load_anyway': 'Load anyway',
    'models.load_anyway_hint': 'May fail if memory really runs out.',
    'models.unload': 'Unload',
    'models.loaded': 'loaded',
    'models.loading': 'loading …',
    'models.profiled': 'measured',
    'models.not_profiled': 'not measured',
    'models.vision': 'Images',
    'models.vision_title': 'This model can read images.',
    'models.col_name': 'Name',
    'models.col_size': 'Size',
    'models.col_source': 'Source',
    'models.col_profile': 'Profile',
    'models.col_state': 'State',
    'source.imported': 'imported',
    'source.folder': 'from folder',
    'keys.lead': 'Each client gets its own key. Block one and the others keep working.',
    'keys.auth_off': 'Authentication is off: /v1 currently accepts every request, with or without a key.',
    'keys.new': 'New key',
    'keys.create': 'Create',
    'keys.name': 'Name',
    'keys.name_hint': 'Best the client that uses it, such as "Open WebUI" or "Home Assistant". 1 to 40 characters.',
    'keys.name_length': 'The name must be 1 to 40 characters long.',
    'keys.name_taken': 'A key with this name exists already.',
    'keys.created': 'Key "{name}" created',
    'keys.copy_now': 'Copy it now: it is shown only this once.',
    'keys.rename': 'Rename',
    'keys.rename_title': 'Rename "{name}"',
    'keys.block': 'Block',
    'keys.unblock': 'Unblock',
    'keys.blocked_done': '"{name}" blocked.',
    'keys.unblocked_done': '"{name}" unblocked.',
    'keys.delete': 'Delete',
    'keys.delete_title': 'Delete key "{name}"?',
    'keys.delete_text': 'Clients using this key are refused (401) from then on. This cannot be undone.',
    'keys.deleted': 'Key "{name}" deleted.',
    'keys.empty': 'No keys yet. Create one for each client.',
    'keys.footnote': 'Only a fingerprint of the key and its first characters are stored, for recognition.',
    'keys.col_name': 'Name',
    'keys.col_key': 'Key',
    'keys.col_last_used': 'Last used',
    'keys.col_requests': 'Requests',
    'keys.col_status': 'Status',
    'keys.never': 'never',
    'keys.active': 'active',
    'keys.blocked': 'blocked',
    'settings.restart_hint': 'Changes restart a running server.',
    'settings.app_only': 'Model folder, server mode and the admin password are set in the app.',
    'settings.port': 'Port',
    'settings.port_hint': '1024 to 65535. After a change this page moves to the new address.',
    'settings.port_invalid': 'Port must be between 1024 and 65535',
    'settings.accelerator': 'Accelerator',
    'settings.acc_auto': 'Automatic (device profile)',
    'settings.acc_gpu': 'GPU',
    'settings.acc_cpu': 'CPU',
    'settings.auto_switch': 'Switch models on request',
    'settings.cors': 'Allow browser clients (CORS)',
    'settings.autostart': 'Start after reboot (if it was running)',
    'settings.conversation_reuse': 'Reuse conversation',
    'settings.conversation_reuse_hint': 'Keeps the last conversation in memory so follow-up messages don\'t re-read the whole history. Turn off if a model behaves oddly.',
    'settings.internet_access': 'Internet access',
    'settings.internet_access_hint': 'Lets PocketNode download images from links. Later also used for web search.',
    'settings.idle_unload': 'Unload model when idle',
    'settings.idle_off': 'Never',
    'settings.idle_minutes': '{minutes} min',
    'settings.context': 'Context size',
    'settings.context_tokens': '{tokens} tokens',
    'settings.context_hint': 'Takes effect the next time a model is loaded. More context needs more memory. Models with a fixed size keep theirs.',
    'settings.auth_off': 'Turn off authentication',
    'settings.auth_off_text': 'Anyone on your network can then use the server. Only do this on a trusted network.',
    'settings.restart': 'Restart server',
    'settings.restart_title': 'Restart the server?',
    'settings.restart_text': 'Running requests are cut off. The page reconnects by itself afterwards.',
    'settings.unchanged': 'Nothing changed.',
    'settings.saved': 'Saved.',
    'opt.title': 'Engine optimization',
    'opt.hint': 'Measures GPU, NPU and CPU thread counts with the installed model and picks the setting that answers a typical request (1500 tokens in, 300 out) fastest. The winner is then tried with two kinds of speculative decoding and, on the CPU, YNNPACK; an option is kept only if it is at least 5 percent faster.',
    'opt.pause_warning': 'While measuring, the server takes no requests. It takes a few minutes.',
    'opt.model': 'Model',
    'opt.model_measured': '{model} (measured)',
    'opt.start': 'Start optimization',
    'opt.not_started': 'Not started: a measurement is running already or there is no model.',
    'opt.progress_label': 'Measurement progress',
    'opt.starting': 'Starting …',
    'opt.running': 'Candidate {index} of {total}: {candidate}',
    'opt.result': 'Last measurement',
    'opt.no_result': 'No measurement yet.',
    'opt.measured': '{model} · measured on {date}',
    'opt.candidate_cpu': 'CPU · threads: {threads}',
    'opt.candidate_speculative': 'speculative decoding',
    'opt.candidate_speculative_adaptive': 'adaptive speculative decoding',
    'opt.with_option': '{label} + {option}',
    'opt.row_title': '{candidate} · {outcome}',
    'opt.outcome_ok': 'OK',
    'opt.outcome_failed': 'failed',
    'opt.outcome_oom': 'not enough memory',
    'opt.outcome_unavailable': 'not available',
    'opt.metric_load': 'loading {value} s',
    'opt.metric_prefill': 'read {value} tok/s',
    'opt.metric_decode': 'write {value} tok/s',
    'opt.metric_memory': '{value} MB',
    'opt.metric_typical': 'typical request {value} s',
    'opt.error_gpu_unavailable': 'no OpenCL library found',
    'opt.error_npu_libraries_missing': 'no NPU libraries added',
    'opt.error_too_few_tokens': 'too few tokens for a measurement',
    'opt.error_too_few_tokens_count': 'too few tokens for a measurement (produced: {tokens})',
    'opt.error_insufficient_memory': '{required} MiB required, {free} MiB free',
    'opt.winner_cpu': 'Winner: CPU, threads: {threads}, memory factor {factor}',
    'opt.winner_other': 'Winner: {accelerator}, memory factor {factor}',
    'opt.winner_speculative_on': 'Speculative decoding on',
    'opt.winner_speculative_adaptive': 'Speculative decoding on (adaptive)',
    'opt.winner_ynnpack_on': 'YNNPACK on',
    'opt.options_not_tested': 'Engine options not tested – device too warm. Measure again later to try them.',
    'log.filter': 'Level',
    'log.filter_all': 'All entries',
    'log.filter_warn': 'Warnings and errors',
    'log.filter_error': 'Errors only',
    'log.copy_all': 'Copy all',
    'log.empty': 'No entries yet.',
    'level.info': 'Info',
    'level.warn': 'Warning',
    'level.error': 'Error',
    'chat.new': 'New chat',
    'chat.list': 'Chats',
    'chat.browser_only': 'Chats are stored in this browser only.',
    'chat.not_saved': 'Chats are not saved: the browser does not let the page write to local storage (blocked or full). Changes are gone after a reload.',
    'chat.save_failed': 'Chat not saved: the browser refuses to store it (storage full or blocked). Delete old chats.',
    'chat.not_answered': 'not answered',
    'chat.resend': 'Resend',
    'chat.untitled': 'New chat',
    'chat.rename': 'Rename',
    'chat.rename_title': 'Rename chat',
    'chat.title_label': 'Title',
    'chat.delete': 'Delete',
    'chat.delete_title': 'Delete chat "{title}"?',
    'chat.delete_text': 'The history is deleted from this browser. This cannot be undone.',
    'chat.model': 'Model',
    'chat.model_missing': '{model} (not installed)',
    'chat.system': 'System instruction',
    'chat.system_title': 'System instruction',
    'chat.system_hint': 'Applies to this chat only and goes to the model with every message. Leave empty for none.',
    'chat.system_line': 'System instruction: {text}',
    'chat.history': 'Conversation',
    'chat.empty': 'Write a message to test a model. You can attach text, code and PDF files, and images if the model can read them.',
    'chat.message': 'Message',
    'chat.placeholder_model': 'Message to {model}',
    'chat.hint': 'Enter sends, Shift+Enter starts a new line. Up to {max} files of at most {mb} MB each.',
    'chat.send': 'Send',
    'chat.stop': 'Stop',
    'chat.attach': 'Attach file',
    'chat.attachments': 'Attachments',
    'chat.remove_file': 'Remove {name}',
    'chat.reading': 'reading …',
    'chat.tokens_estimate': '≈ {tokens} tokens',
    'chat.too_many_files': 'At most {max} files per message.',
    'chat.file_too_large': '{name} is larger than {mb} MB.',
    'chat.file_unsupported': '{name}: only text, code and PDF files can be attached.',
    'chat.file_not_text': '{name} is not a text file.',
    'chat.file_no_text_layer': '{name} has no text layer (scanned?). Text recognition is not available.',
    'chat.file_locked': '{name} is password protected.',
    'chat.file_unreadable': '{name} could not be read.',
    'chat.context_title': 'Very long input',
    'chat.context_text': 'History and attachments come to about {tokens} tokens; the model holds {context} tokens. The answer may fail or no longer know the beginning.',
    'chat.context_text_unknown': 'History and attachments come to about {tokens} tokens. That is a lot for a model on a phone: the answer may take long or fail.',
    'chat.send_anyway': 'Send anyway',
    'chat.running': 'Answer running …',
    'chat.loading_model': 'Loading {model} …',
    'chat.stopped': 'stopped',
    'chat.stats_tokens': '{tokens} tokens',
    'chat.stats_speed': '{value} tokens/s',
    'chat.stats_reused': 'conversation reused',
    'chat.add_image': 'Add image',
    'chat.image': 'Image',
    'chat.image_n': 'Image {n}',
    'chat.image_enlarge': 'Show image {n} large',
    'chat.image_gone': 'Image no longer in this browser',
    'chat.image_hint': 'Images: at most {max} per request – images from earlier in the chat count too. Paste and drag and drop work as well.',
    'chat.image_missing': 'An image of this chat is no longer stored in this browser. Start a new chat.',
    'chat.image_too_large': '{name} is larger than 10 MB even when scaled down.',
    'chat.image_unreadable': '{name} could not be read as an image.',
    'chat.image_unsupported': '{name}: only JPEG, PNG, WebP and GIF.',
    'chat.images_not_saved': 'Images are not saved: the browser does not allow IndexedDB (blocked or full). They can be sent in this session but are gone after a reload.',
    'chat.no_vision': '{model} cannot read images. Choose a model marked "Images" or remove the images.',
    'chat.no_vision_short': '{model} cannot read images.',
    'chat.history_images_no_vision': 'This chat contains images and {model} cannot read images. Choose a model marked "Images" or start a new chat.',
    'chat.option_vision': '{model} · Images',
    'chat.too_many_images_message': 'At most {max} images per message.',
    'chat.too_many_images_title': 'Too many images',
    'chat.not_sent_changed': 'Not sent: the chat was changed in another tab. Send the message again.',
    'chat.too_many_images_text': 'A request may contain at most {max} images. The earlier conversation goes along every time and already has {history} images – with this message it would be {total}. Send the images in a new chat or remove some.',
    'thermal.none': 'normal',
    'thermal.light': 'light',
    'thermal.moderate': 'moderate',
    'thermal.severe': 'severe',
    'thermal.critical': 'critical',
    'thermal.emergency': 'emergency',
    'thermal.shutdown': 'shutdown',
    'profile.measured': 'profile "measured"',
    'profile.bundled': 'profile "bundled"',
    'profile.none': 'no profile',
    'profile.optimizing': 'optimization running',
    'caller.web_chat': 'Web chat',
    'caller.app_test': 'App test chat',
    'caller.open': 'no key',
    'caller.unknown_key': 'unknown key',
    'outcome.ok': 'OK',
    'outcome.error': 'error',
    'outcome.cancelled': 'cancelled',
    'error.network': 'No connection to the server.',
    'error.not_signed_in': 'Please sign in.',
    'error.csrf': 'Request refused. Reload the page.',
    'error.queue_full': 'The queue is full',
    'error.too_hot': 'The device is too hot',
    'error.optimizing': 'The engine is currently being optimized for this device',
    'error.no_model': 'No model is loaded and none is installed',
    'error.model_not_found': 'This model is not installed.',
    'error.model_load_failed': 'The model could not be loaded. Details are in the log.',
    'error.insufficient_memory': 'Not enough free memory for this model.',
    'error.insufficient_memory_detail': 'Not enough free memory for \'{model}\': {required} MB needed, {free} MB free',
    'error.unavailable': 'Not available right now. Try again in a moment.',
    'error.key_not_found': 'This key does not exist any more.',
    'error.invalid_settings': 'Invalid setting. Check the values.',
    'error.port_in_use': 'Port {port} is in use – setting not applied.',
    'error.keys_unreadable': 'The stored key list cannot be read, so keys cannot be changed. If this stays after restarting the app, only clearing the app data helps: it resets the keys, but also deletes the admin password, the settings and imported models.',
    'error.internal': 'Internal error. Details are in the log.',
    'error.model_not_loaded': 'The model is not loaded and automatic model switching is turned off.',
    'error.sign_in_locked': 'Too many failed attempts. Try again later.',
    'error.context_length': 'The input is longer than the model\'s context window.',
    'error.too_large': 'The request is too large.',
    'error.invalid_request': 'The request was invalid. Reload the page.',
    'error.not_found': 'Not found.',
    'error.stream_incomplete': 'The answer ended early.',
    'error.too_many_images': 'Too many images in the request (at most 4, history included).',
    'error.image_too_large': 'An image is larger than 10 MB.',
    'error.unsupported_image': 'An image has an unsupported format (only JPEG, PNG, WebP, GIF).',
    'error.images_not_supported': 'This model cannot read images.',
    'error.internet_disabled': 'Internet access is off: images from links are not downloaded.',
    'error.image_download_failed': 'An image could not be downloaded.',
    'error.image_not_allowed_here': 'Images are only allowed in user messages.',
    'error.generic': 'That did not work (HTTP {status}, {code}).',
  },
};

/** "de" or "en". */
export const lang = (navigator.language || '').toLowerCase().startsWith('de') ? 'de' : 'en';

const locale = lang === 'de' ? 'de-DE' : ((navigator.language || '').toLowerCase().startsWith('en') ? navigator.language : 'en-US');

document.documentElement.lang = lang;

/** Text for key; {name} placeholders are filled from params. Unknown keys show as themselves. */
export function t(key, params) {
  const text = lookup(key);
  if (!params) return text;
  return text.replace(/\{([a-z_]+)\}/g, (match, name) => (params[name] == null ? match : String(params[name])));
}

function lookup(key) {
  return STRINGS[lang][key] ?? STRINGS.en[key] ?? key;
}

/** Fills static markup: data-i18n sets the text, data-i18n-label the aria-label (keys checked in WebAssetsTest). */
export function applyStatic(root) {
  for (const node of root.querySelectorAll('[data-i18n]')) node.textContent = lookup(node.dataset.i18n);
  for (const node of root.querySelectorAll('[data-i18n-label]')) node.setAttribute('aria-label', lookup(node.dataset.i18nLabel));
}

// Formats

export function fmtNumber(value, digits = 0) {
  return new Intl.NumberFormat(locale, { minimumFractionDigits: digits, maximumFractionDigits: digits }).format(value);
}

/** 0.62 → "62 %". */
export function fmtPercent(share) {
  return new Intl.NumberFormat(locale, { style: 'percent', maximumFractionDigits: 0 }).format(share);
}

/** Megabytes as "850 MB" or "2,1 GB". */
export function fmtMb(mb) {
  return mb >= 1024 ? `${fmtNumber(mb / 1024, 1)} GB` : `${fmtNumber(mb)} MB`;
}

export function fmtBytes(bytes) {
  return fmtMb(bytes / (1024 * 1024));
}

/** Milliseconds as "6,4 s". */
export function fmtSeconds(ms) {
  return `${fmtNumber(ms / 1000, 1)} s`;
}

/** "19:12:04". */
export function fmtTime(millis) {
  return new Intl.DateTimeFormat(locale, { hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' }).format(millis);
}

export function fmtDateTime(millis) {
  return new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' }).format(millis);
}

/** "vor 2 Min." / "2 min. ago". */
export function fmtRelative(millis) {
  const seconds = Math.round((millis - Date.now()) / 1000);
  const format = new Intl.RelativeTimeFormat(locale, { numeric: 'auto', style: 'short' });
  const abs = Math.abs(seconds);
  if (abs < 60) return format.format(seconds, 'second');
  if (abs < 3600) return format.format(Math.round(seconds / 60), 'minute');
  if (abs < 86400) return format.format(Math.round(seconds / 3600), 'hour');
  if (abs < 86400 * 14) return format.format(Math.round(seconds / 86400), 'day');
  return format.format(Math.round(seconds / (86400 * 7)), 'week');
}

// Texts for values the server sends as codes

export function thermalText(level) {
  const texts = {
    none: t('thermal.none'),
    light: t('thermal.light'),
    moderate: t('thermal.moderate'),
    severe: t('thermal.severe'),
    critical: t('thermal.critical'),
    emergency: t('thermal.emergency'),
    shutdown: t('thermal.shutdown'),
  };
  return texts[level] ?? (level || '–');
}

export function profileText(profile) {
  switch (profile) {
    case 'measured': return t('profile.measured');
    case 'bundled': return t('profile.bundled');
    case 'none': return t('profile.none');
    case 'optimizing': return t('profile.optimizing');
    default: return profile || null;
  }
}

/** "gpu" → "GPU". */
export function acceleratorText(accelerator) {
  return accelerator ? accelerator.toUpperCase() : null;
}

export function sourceText(source) {
  return source === 'folder' ? t('source.folder') : t('source.imported');
}

/** Who made a request: the key's name, or the kind of caller. */
export function callerText(caller, keyName) {
  switch (caller) {
    case 'web_chat': return t('caller.web_chat');
    case 'app_test': return t('caller.app_test');
    case 'open': return t('caller.open');
    default: return keyName || t('caller.unknown_key');
  }
}

export function outcomeText(outcome) {
  switch (outcome) {
    case 'ok': return t('outcome.ok');
    case 'cancelled': return t('outcome.cancelled');
    default: return t('outcome.error');
  }
}

export function levelText(level) {
  switch (level) {
    case 'warn': return t('level.warn');
    case 'error': return t('level.error');
    default: return t('level.info');
  }
}

/**
 * An ApiError (or anything thrown) as a sentence in the page's language. Only the error code is read: the
 * server's message is English and stays out of the page.
 */
export function errorText(error) {
  switch (error?.code) {
    case 'network': return t('error.network');
    case 'not_signed_in': return t('error.not_signed_in');
    case 'csrf_check_failed': return t('error.csrf');
    case 'invalid_password': return t('login.wrong');
    case 'sign_in_locked': return t('error.sign_in_locked');
    case 'password_not_set': return t('login.no_password');
    case 'queue_full': return t('error.queue_full');
    case 'too_hot': return t('error.too_hot');
    case 'optimizing': return t('error.optimizing');
    case 'no_model': return t('error.no_model');
    case 'model_not_found': return t('error.model_not_found');
    case 'model_not_loaded': return t('error.model_not_loaded');
    case 'model_load_failed': return t('error.model_load_failed');
    case 'insufficient_memory':
      return error.requiredMb != null && error.availableMb != null
        ? t('error.insufficient_memory_detail', { model: error.model ?? '–', required: error.requiredMb, free: error.availableMb })
        : t('error.insufficient_memory');
    case 'unavailable': return t('error.unavailable');
    case 'context_length_exceeded': return t('error.context_length');
    case 'request_too_large': return t('error.too_large');
    case 'invalid_json': return t('error.invalid_request');
    case 'not_found':
    case 'request_not_found': return t('error.not_found');
    case 'key_not_found': return t('error.key_not_found');
    case 'key_name_taken': return t('keys.name_taken');
    case 'invalid_key_name': return t('keys.name_length');
    case 'invalid_settings': return t('error.invalid_settings');
    case 'port_in_use': return t('error.port_in_use', { port: error?.port ?? '–' });
    case 'keys_unreadable': return t('error.keys_unreadable');
    case 'optimization_not_started': return t('opt.not_started');
    case 'stream_incomplete': return t('error.stream_incomplete');
    case 'too_many_images': return t('error.too_many_images');
    case 'image_too_large': return t('error.image_too_large');
    case 'unsupported_image': return t('error.unsupported_image');
    case 'images_not_supported': return t('error.images_not_supported');
    case 'internet_disabled': return t('error.internet_disabled');
    case 'image_download_failed': return t('error.image_download_failed');
    case 'image_not_allowed_here': return t('error.image_not_allowed_here');
    case 'internal_error': return t('error.internal');
    default: return t('error.generic', { status: error?.status ?? '–', code: error?.code ?? 'unknown' });
  }
}
