package com.rpauyll.notified

import java.util.Locale

/** A Hebrew string that changes with how the user wants to be addressed: male, female, neutral (before they chose). */
data class G(val m: String, val f: String, val n: String)

class T(val lang: String, private val gender: String?) {
    val he get() = lang == "he"
    val locale: Locale get() = if (he) Locale.forLanguageTag("he-IL") else Locale.UK

    operator fun get(k: String, vararg v: Pair<String, Any>): String {
        var s = when (val raw = (if (he) HE[k] else EN[k]) ?: EN[k] ?: k) {
            is G -> when (gender) { "m" -> raw.m; "f" -> raw.f; else -> raw.n }
            else -> raw.toString()
        }
        v.forEach { (a, b) -> s = s.replace("{$a}", b.toString()) }
        return s
    }

    companion object {
        val EN: Map<String, Any> = mapOf(
            "chooseLang" to "Choose your language · בחירת שפה", "genderQ" to "Male or female?", "male" to "Male", "female" to "Female",
            "settings" to "Settings", "back" to "Back", "cancel" to "Cancel", "failed" to "That didn't work. Please try again.",
            "waiting" to "Waiting for you", "earlier" to "Earlier", "now" to "now", "minAgo" to "{n} min ago",
            "emptyT" to "All quiet", "emptyS" to "When something at home needs you, it shows up here.",
            "clearAll" to "Clear", "clear" to "Clear this message", "openLink" to "Open the page", "picture" to "Picture", "sure" to "Are you sure?",
            "tooOldBtn" to "The buttons are too old to use.",
            // pairing
            "pairT" to "Connect to your server", "pairS" to "On the server, run \"notified pair\". Then scan the code it shows.",
            "scanCode" to "Scan the code", "typeCode" to "Type it instead", "pServer" to "Server", "pCode" to "Code", "connect" to "Connect", "connecting" to "Connecting…",
            "scanHint" to "Point the camera at the code", "notCode" to "That isn't a Notified code.",
            "pairHttp" to "This address isn't encrypted (http). Fine at home, not over the internet.",
            "pairNoServer" to "Can't reach that server from here.", "pairBadCode" to "The code is wrong or too old. Make a new one.",
            "pairWait" to "Too many wrong codes. Wait a minute.", "pairNotUs" to "Something answered, but it isn't Notified.",
            "pairBadAddr" to "That address doesn't look right.", "pairShort" to "The code has 8 letters and numbers.",
            "replaceS" to "This phone is already connected to {s}. Connecting here replaces it and clears your messages.",
            // connection
            "link_on" to "Connected", "link_connecting" to "Connecting…", "link_waiting" to "No connection. Trying again.", "link_refused" to "This phone was removed from the server",
            "link_off" to "Not connected", "server" to "Server", "sendTest" to "Send a test", "sendTestS" to "Shows a message with a button", "testSent" to "Test sent",
            "disconnect" to "Disconnect", "disconnectQ" to "Disconnect from this server? Your messages are cleared from this phone.",
            "places" to "Connected to it", "thisServer" to "The server itself", "online" to "Online", "offline" to "Offline", "never" to "Never seen",
            // reliability
            "relT" to "Make sure alerts arrive", "relNotif" to "Allow notifications", "relNotifS" to "Without this, nothing can show up.",
            "relBat" to "Keep the connection while the phone sleeps", "relBatS" to "Android otherwise delays alerts to save battery.", "allow" to "Allow", "relOk" to "Everything is set",
            // settings
            "alerts" to "Alerts", "unlock" to "Unlock to answer", "unlockS" to "Buttons do nothing while the phone is locked", "unlockFirst" to "Unlock the phone first, then tap again.",
            "sounds" to "Sounds and vibration", "soundsS" to "Opens Android's settings for Notified", "from" to "Alerts from", "mutedS" to "Silent, only shown in the app",
            "display" to "Display", "theme" to "Look", "th_system" to "Like the phone", "th_light" to "Light", "th_dark" to "Dark",
            "calm" to "Calm mode", "calmS" to "No movement on the screen", "language" to "Language", "address" to "How to address you",
            "app" to "The app", "shareApp" to "Share this app", "shareAppSub" to "Sends the app file (APK) to a friend",
            // notifications
            "chUrgent" to "Urgent", "chNormal" to "Normal", "chQuiet" to "Quiet", "chLink" to "Connection",
            "sending" to "Sending…", "noServer" to "Couldn't reach your server. Check before you try again.", "tooOld" to "This button is too old to use.", "gone" to "This button isn't available any more.",
            "updates" to "Updates", "updTitle" to "A new version is ready", "updBody" to "Version {v} is ready. It takes a few seconds, and your messages stay.",
            "updNow" to "Update", "updLater" to "Later", "updAllow" to "Allow",
            "updPermission" to "The first time, Android asks you to allow updates. Turn on the switch, come back here and tap Update again.",
            "updDownloading" to "Downloading… {p}%", "updFailed" to "The update didn't work. Try again later.",
            "updChecking" to "Checking…", "updLatest" to "You have the latest version", "updOffline" to "Can't reach the update server right now",
            "updReady" to "Version {v} is ready. Tap to update.", "updTap" to "Tap to check for a new version",
        )
        val HE: Map<String, Any> = mapOf(
            "chooseLang" to "Choose your language · בחירת שפה", "genderQ" to "איך לפנות אליך?", "male" to "זכר", "female" to "נקבה",
            "settings" to "הגדרות", "back" to "חזרה", "cancel" to "ביטול", "failed" to G("זה לא הצליח. נסה שוב.", "זה לא הצליח. נסי שוב.", "זה לא הצליח. אפשר לנסות שוב."),
            "waiting" to G("מחכה לך", "מחכה לך", "מחכה לתשובה"), "earlier" to "קודם", "now" to "עכשיו", "minAgo" to "לפני {n} דק׳",
            "emptyT" to "הכול שקט", "emptyS" to G("כשמשהו בבית יצטרך אותך, תראה את זה כאן.", "כשמשהו בבית יצטרך אותך, תראי את זה כאן.", "כשמשהו בבית ידרוש טיפול, זה יופיע כאן."),
            "clearAll" to "ניקוי", "clear" to "ניקוי ההודעה", "openLink" to "פתיחת העמוד", "picture" to "תמונה", "sure" to G("אתה בטוח?", "את בטוחה?", "בטוח?"),
            "tooOldBtn" to "הכפתורים ישנים מדי לשימוש.",
            "pairT" to "חיבור לשרת שלך", "pairS" to G("הרץ בשרת את הפקודה \"notified pair\", ואז סרוק את הקוד שמופיע.", "הריצי בשרת את הפקודה \"notified pair\", ואז סרקי את הקוד שמופיע.", "מריצים בשרת את הפקודה \"notified pair\", וסורקים את הקוד שמופיע."),
            "scanCode" to "סריקת הקוד", "typeCode" to "הקלדה במקום סריקה", "pServer" to "שרת", "pCode" to "קוד", "connect" to "חיבור", "connecting" to "מתחבר…",
            "scanHint" to G("כוון את המצלמה לקוד", "כווני את המצלמה לקוד", "מכוונים את המצלמה לקוד"), "notCode" to "זה לא קוד של Notified.",
            "pairHttp" to "הכתובת לא מוצפנת (http). בבית זה בסדר, דרך האינטרנט לא.",
            "pairNoServer" to "אין גישה לשרת הזה מכאן.", "pairBadCode" to G("הקוד שגוי או ישן מדי. צור קוד חדש.", "הקוד שגוי או ישן מדי. צרי קוד חדש.", "הקוד שגוי או ישן מדי. צריך קוד חדש."),
            "pairWait" to G("יותר מדי קודים שגויים. חכה דקה.", "יותר מדי קודים שגויים. חכי דקה.", "יותר מדי קודים שגויים. צריך לחכות דקה."), "pairNotUs" to "משהו ענה, אבל זה לא Notified.",
            "pairBadAddr" to "הכתובת לא נראית תקינה.", "pairShort" to "בקוד יש 8 אותיות ומספרים.",
            "replaceS" to "הטלפון כבר מחובר אל {s}. חיבור כאן יחליף אותו וינקה את ההודעות.",
            "link_on" to "מחובר", "link_connecting" to "מתחבר…", "link_waiting" to "אין חיבור. מנסה שוב.", "link_refused" to "הטלפון הוסר מהשרת",
            "link_off" to "לא מחובר", "server" to "שרת", "sendTest" to "שליחת בדיקה", "sendTestS" to "מציגה הודעה עם כפתור", "testSent" to "הבדיקה נשלחה",
            "disconnect" to "ניתוק", "disconnectQ" to "להתנתק מהשרת הזה? ההודעות יימחקו מהטלפון.",
            "places" to "מחוברים אליו", "thisServer" to "השרת עצמו", "online" to "מחובר", "offline" to "לא מחובר", "never" to "עוד לא התחבר",
            "relT" to "כדי שההתראות יגיעו", "relNotif" to "אישור להתראות", "relNotifS" to "בלי זה שום דבר לא יופיע.",
            "relBat" to "חיבור גם כשהטלפון ישן", "relBatS" to "אחרת אנדרואיד מעכב התראות כדי לחסוך בסוללה.", "allow" to "אישור", "relOk" to "הכול מוכן",
            "alerts" to "התראות", "unlock" to "פתיחת נעילה לפני תשובה", "unlockS" to "הכפתורים לא פועלים כשהטלפון נעול", "unlockFirst" to G("פתח את הנעילה ואז לחץ שוב.", "פתחי את הנעילה ואז לחצי שוב.", "פותחים את הנעילה ולוחצים שוב."),
            "sounds" to "צלילים ורטט", "soundsS" to "פותח את הגדרות אנדרואיד של Notified", "from" to "התראות מ־", "mutedS" to "שקט, מופיע רק באפליקציה",
            "display" to "תצוגה", "theme" to "מראה", "th_system" to "כמו הטלפון", "th_light" to "בהיר", "th_dark" to "כהה",
            "calm" to "מצב רגוע", "calmS" to "בלי תנועה על המסך", "language" to "שפה", "address" to "איך לפנות אליך",
            "app" to "האפליקציה", "shareApp" to "שיתוף האפליקציה", "shareAppSub" to "שליחת קובץ האפליקציה (APK) לחבר או לחברה",
            "chUrgent" to "דחוף", "chNormal" to "רגיל", "chQuiet" to "שקט", "chLink" to "חיבור",
            "sending" to "שולח…", "noServer" to G("אין גישה לשרת. בדוק לפני שתנסה שוב.", "אין גישה לשרת. בדקי לפני שתנסי שוב.", "אין גישה לשרת. כדאי לבדוק לפני ניסיון נוסף."),
            "tooOld" to "הכפתור הזה ישן מדי לשימוש.", "gone" to "הכפתור הזה כבר לא זמין.",
            "updates" to "עדכונים", "updTitle" to "יש גרסה חדשה", "updBody" to "גרסה {v} מוכנה. העדכון לוקח כמה שניות, וההודעות נשמרות.",
            "updNow" to "לעדכן", "updLater" to "אחר כך", "updAllow" to "לאישור",
            "updPermission" to "בפעם הראשונה אנדרואיד מבקש אישור להתקין עדכונים. מפעילים את המתג, חוזרים לכאן ולוחצים שוב על עדכון.",
            "updDownloading" to "ההורדה בדרך… {p}%", "updFailed" to "העדכון לא הצליח. אפשר לנסות שוב מאוחר יותר.",
            "updChecking" to "בבדיקה…", "updLatest" to "יש לך את הגרסה האחרונה", "updOffline" to "אין חיבור לשרת העדכונים כרגע",
            "updReady" to "גרסה {v} מוכנה, נוגעים כדי לעדכן", "updTap" to "נוגעים כדי לבדוק אם יש גרסה חדשה",
        )
    }
}
