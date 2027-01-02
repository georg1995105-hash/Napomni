"""One disposable Android emulator with synthetic data only."""
import base64
import hashlib
import pathlib
import re
import subprocess
import time
import xml.etree.ElementTree as ET

PKG = "pro.veor.d3reminder"


def adb(*args, binary=False):
    return subprocess.check_output(["adb", "-s", "emulator-5584", *map(str, args)],
                                   timeout=60, text=not binary)


def shell(*args):
    return adb("shell", *args).strip()


def screen():
    shell("uiautomator", "dump", "/data/local/tmp/window.xml")
    return ET.fromstring(shell("cat", "/data/local/tmp/window.xml"))


def find(label, enabled=False, limit=25):
    deadline = time.monotonic() + limit
    while time.monotonic() < deadline:
        try:
            root = screen()
            for node in root.iter("node"):
                if node.get("package") != PKG or (enabled and node.get("enabled") != "true"):
                    continue
                values = (node.get("text"), node.get("content-desc"), node.get("class"))
                # Merged semantics on a clickable card can expose a whole row of labels.
                exact_line = not enabled and any(label in (v or "").splitlines() for v in values[:2])
                if label in values or exact_line or (label == "Добавить срок" and (values[0] or "").lstrip("+ ").strip() == label):
                    return node
        except (ET.ParseError, subprocess.CalledProcessError):
            pass
        time.sleep(.35)
    raise AssertionError("Missing UI element: " + label)


def tap(label):
    x, y, right, bottom = map(int, re.findall(r"\d+", find(label, True).get("bounds")))
    shell("input", "tap", (x + right) // 2, (y + bottom) // 2)


def capture(name, label):
    find(label)
    assert any(PKG in line and "mCurrentFocus=" in line for line in shell("dumpsys", "window").splitlines())
    png = adb("exec-out", "screencap", "-p", binary=True)
    assert png.startswith(b"\x89PNG\r\n\x1a\n")
    hierarchy = ET.tostring(screen(), encoding="utf-8")
    assert any(PKG in line and "mCurrentFocus=" in line for line in shell("dumpsys", "window").splitlines())
    print("HIERARCHY_SHA256", name, hashlib.sha256(hierarchy).hexdigest())
    print("SCREEN", name, len(png), hashlib.sha256(png).hexdigest())
    data = base64.b64encode(png).decode()
    for pos in range(0, len(data), 6000):
        print("PNG", name, pos, data[pos:pos + 6000])


def memory_sample(label):
    output = shell("dumpsys", "meminfo", PKG)
    value = re.search(r"TOTAL PSS:\s+(\d+)", output)
    if value:
        print("PSS_KIB", label, value[1], flush=True)


def launch():
    for attempt in range(2):
        result = shell("am", "start", "-W", "-n", PKG + "/.MainActivity")
        print("LAUNCH", result, flush=True)
        assert "Status: ok" in result
        try:
            find("Настройки уведомлений", limit=15)
            return
        except AssertionError:
            crash = shell("logcat", "-b", "crash", "-d", "-t", "100")
            if PKG in crash or attempt:
                raise
            print("RETRY_AFTER_REPLACEMENT", flush=True)


def run(backup_upgrade=False):
    assert shell("getprop", "ro.kernel.qemu") == "1" or shell("getprop", "ro.boot.qemu") == "1"
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard")
    shell("svc", "power", "stayon", "true")
    for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        shell("settings", "put", "global", key, "0")
    shell("settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
    assert "Success" in adb("install", "-t", "old.apk")
    shell("pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")
    shell("cmd", "appops", "set", PKG, "SCHEDULE_EXACT_ALARM", "allow")
    launch()
    tap("Добавить срок")
    tap("android.widget.EditText")
    for attempt in range(2):
        if attempt:
            shell("input", "keyevent", "KEYCODE_MOVE_END")
            shell("input", "keyevent", *(["KEYCODE_DEL"] * 24))
            for char in "UpdateCheck":
                shell("input", "text", char)
        else:
            shell("input", "text", "UpdateCheck")
        if find("android.widget.EditText").get("text") == "UpdateCheck":
            break
    else:
        raise AssertionError("Unexpected editor value")
    if "mInputShown=true" in shell("dumpsys", "input_method"):
        shell("input", "keyevent", "KEYCODE_BACK")
    tap("Сохранить")
    find("Настройки уведомлений")
    find("UpdateCheck")
    assert "UpdateCheck" in ET.tostring(screen(), encoding="unicode")
    memory_sample("before")
    shell("am", "force-stop", PKG)
    result = subprocess.run(["adb", "-s", "emulator-5584", "install", "-r", "-t", "new.apk"],
                            capture_output=True, text=True, timeout=90)
    print("UPDATE_RESULT", result.stdout, result.stderr, flush=True)
    assert result.returncode == 0 and "Success" in result.stdout
    assert "versionCode=10 " in shell("dumpsys", "package", PKG)
    installed = shell("pm", "path", PKG).removeprefix("package:")
    assert shell("sha256sum", installed).split()[0] == hashlib.sha256(pathlib.Path("new.apk").read_bytes()).hexdigest()
    time.sleep(2)
    launch()
    find("UpdateCheck")
    memory_sample("after")
    print("INSTALL_OVER_WITH_DATA_OK")
    if backup_upgrade:
        tap("Обновления")
        tap("Резервная копия")
        find("Создать копию")
        find("Восстановить из файла")
        tap("Создать копию")
        find("Повторите пароль")
        tap("Отмена")
        tap("Закрыть")
        find("UpdateCheck")
        print("BACKUP_DIALOG_CANCEL_PRESERVED_REMINDER")
        return
    capture("tabs", "Лента")
    tap("Лента")
    find("Прикрепить файл")
    tap("android.widget.EditText")
    shell("input", "text", "SharedFeed103")
    tap("Отправить")
    capture("common", "SharedFeed103")
    tap("Копировать")
    tap("Вставить")
    assert find("android.widget.EditText").get("text") == "SharedFeed103"
    print("PASTE_OK")
    shell("pm", "grant", PKG, "android.permission.CAMERA")
    for action in ("Галерея", "Файлы", "Камера", "Видео"):
        tap("Прикрепить файл")
        if action == "Галерея":
            capture("attachments", "Камера")
            labels = ("Галерея","Камера","Видео","Файлы")
            bounds = [list(map(int,re.findall(r"\d+", find(v,True).get("bounds")))) for v in labels]
            assert all(bounds[i][2] <= bounds[i+1][0] for i in range(3)), bounds
            assert len({b[1] for b in bounds})==1 and bounds[0][1] > 800, bounds
            print("BOTTOM_ACTIONS_IN_ORDER",bounds)
        tap(action)
        time.sleep(2)
        top = next((ln for ln in shell("dumpsys", "activity", "activities").splitlines() if "mResumedActivity" in ln or "topResumedActivity" in ln), "")
        print("EXTERNAL", action, top[:240], flush=True)
        if not top or PKG in top:
            assert action in ("Камера","Видео") and "No activity found" in shell("cmd","package","resolve-activity","--brief","-a","android.media.action.IMAGE_CAPTURE" if action=="Камера" else "android.media.action.VIDEO_CAPTURE"), top
        else:
            for _ in range(5):
                shell("input","keyevent","KEYCODE_BACK")
                time.sleep(.65)
                if any(PKG in ln and "mCurrentFocus" in ln for ln in shell("dumpsys","window").splitlines()):
                    break
        find("Прикрепить файл")
    tap("Подключить устройства")
    find("Выбрать файл активации")
    find("Сканировать QR")
    tap("Закрыть")
    tap("Напоминания")
    find("UpdateCheck")
    shell("am", "force-stop", PKG)
    launch()
    tap("Лента")
    find("SharedFeed103")
    tap("Напоминания")
    find("UpdateCheck")
    tap("Лента")
    tap("Сведения")
    tap("Удалить везде")
    find("Удалить из ленты?")
    tap("Удалить везде")
    find("Добавьте текст, фото, видео или файл")
    tap("Напоминания")
    find("UpdateCheck")
    print("COMMON_PERSIST_AND_RETURN_OK")
    find("Голосовая команда")
    capture("week", "Голосовая команда")
    # A refused mic must leave a usable app-owned screen with no external activity.
    mic = "android.permission.RECORD_AUDIO"
    shell("pm", "set-permission-flags", PKG, mic, "user-set", "user-fixed")
    tap("Голосовая команда")
    capture("voice-denied", "Настройки микрофона")
    find("android.widget.EditText")
    tap("Отмена")
    find("UpdateCheck")
    shell("pm", "clear-permission-flags", PKG, mic, "user-set", "user-fixed")
    shell("pm", "grant", PKG, mic)
    tap("Голосовая команда")
    # The hosted emulator has no audio input or guaranteed Russian speech pack.
    # Only the app's own cancel button can satisfy this package-scoped selector.
    capture("voice", "Отмена")
    tap("Отмена")
    find("UpdateCheck")
    print("IN_APP_VOICE_DENIED_AND_CANCEL_OK")
    sent = shell("am", "start", "-W", "-a", "android.intent.action.SEND", "-t", "text/plain",
                 "--es", "android.intent.extra.TEXT", "'Shared завтра в 19:45 за 0 дней'", "-n", PKG + "/.MainActivity")
    assert "Status: ok" in sent, sent
    find("Из другого приложения")
    tap("Проверить")
    find("Новый срок")
    find("Будильник в 19:45")
    find("Shared")
    tap("Сохранить")
    find("Настройки уведомлений")
    capture("tomorrow", "Завтра")
    find("Shared")
    print("SHARE_PREVIEW_AND_SAVE_OK")
    shell("cmd", "appops", "set", PKG, "SCHEDULE_EXACT_ALARM", "allow")
    tap("Настройки уведомлений")
    find("Проверка через минуту", True)
    capture("alarm", "Будильник")
    tap("Проверка через минуту")
    find("Проверка назначена")
    # The probe is an absolute instant. Rebuilding the calendar after a real
    # time-zone broadcast must neither drop nor immediately fire that probe.
    old_zone = shell("getprop", "persist.sys.timezone") or "Etc/UTC"
    zone = "Europe/Paris" if old_zone != "Europe/Paris" else "Europe/Berlin"
    shell("settings", "put", "global", "auto_time_zone", "0")
    started = time.monotonic()
    try:
        shell("cmd", "alarm", "set-timezone", zone)
        assert shell("getprop", "persist.sys.timezone") == zone
        find("Остановить", True, limit=105)
        assert time.monotonic() - started > 35
        print("ALARM_SURVIVED_ZONE_CHANGE")
    finally:
        shell("cmd", "alarm", "set-timezone", old_zone)
    capture("ringing", "Остановить")
    tap("Остановить")
    find("Проверка через минуту")
    tap("Закрыть")
    find("Настройки уведомлений")
    tap("Добавить срок")
    find("Новый срок")
    capture("editor", "За 3 дн.")
    tap("За 7 дн.")
    capture("seven", "За 7 дн.")
    tap("Другое число дней")
    find("Использовать обычный выбор")
    tap("Использовать обычный выбор")
    tap("Отмена")
    tap("Обновления")
    capture("updates", "Проверить обновления")
    tap("Проверить обновления")
    find("Новых версий нет.", limit=85)
    tap("Закрыть")
    find("Shared")
    print("DIALOGS_AND_PUBLIC_OTA_OK")


try:
    import sys
    run(sys.argv[1:] == ["--backup-upgrade"])
except Exception:
    try:
        print(shell("logcat", "-d", "-s", "UpdateCheck:W")[-1500:])
        print(shell("logcat", "-b", "crash", "-d", "-t", "130")[-14000:])
        print(shell("dumpsys", "activity", "exit-info", PKG)[:2300])
        print(ET.tostring(screen(), encoding="unicode")[:16000])
    finally:
        raise
