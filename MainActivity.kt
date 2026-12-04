package ru.travovednik.mailbridge

import android.app.*
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Base64
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.*
import javax.activation.DataHandler
import javax.mail.*
import javax.mail.internet.*
import javax.mail.util.ByteArrayDataSource

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
        }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        val statusTxt = TextView(this).apply {
            text = "Локальный почтовый мост для Obsidian\nПорт: http://127.0.0.1:8765"
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 48)
        }
        val startBtn = Button(this).apply {
            text = "▶ Запустить службу моста"
            setOnClickListener {
                val intent = Intent(this@MainActivity, MailBridgeService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
                else startService(intent)
                statusTxt.text = "✅ Служба запущена (127.0.0.1:8765)\nМожно переходить в Obsidian"
            }
        }
        val stopBtn = Button(this).apply {
            text = "■ Остановить службу"
            setOnClickListener {
                stopService(Intent(this@MainActivity, MailBridgeService::class.java))
                statusTxt.text = "⏹ Служба остановлена"
            }
        }
        layout.addView(statusTxt)
        layout.addView(startBtn)
        layout.addView(stopBtn)
        setContentView(layout)
    }
}

class MailBridgeService : Service() {
    private var server: LocalMailHttpServer? = null

    override fun onCreate() {
        super.onCreate()
        val chId = "mail_bridge_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(chId, "Почтовый мост Obsidian", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(this, chId)
            .setContentTitle("Почта Pro для Obsidian")
            .setContentText("Локальный IMAP/SMTP шлюз активен (127.0.0.1:8765)")
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .build()
        startForeground(1, notif)
        server = LocalMailHttpServer(8765).apply { start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }
    }

    override fun onDestroy() {
        server?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
class LocalMailHttpServer(port: Int) : NanoHTTPD("127.0.0.1", port) {
    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            return jsonResponse(200, """{"ok":true}""")
        }
        return try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            val bodyStr = files["postData"] ?: "{}"
            val req = JSONObject(bodyStr)
            val acc = req.getJSONObject("account")

            when (session.uri) {
                "/folders" -> jsonResponse(200, handleFolders(acc).toString())
                "/messages" -> {
                    val folder = req.optString("folder", "INBOX")
                    val limit = req.optInt("limit", 35)
                    jsonResponse(200, handleMessages(acc, folder, limit).toString())
                }
                "/message" -> {
                    val folder = req.optString("folder", "INBOX")
                    val uid = req.getLong("uid")
                    jsonResponse(200, handleSingleMessage(acc, folder, uid).toString())
                }
                "/send" -> {
                    val mail = req.getJSONObject("mail")
                    handleSend(acc, mail)
                    jsonResponse(200, """{"ok":true}""")
                }
                else -> jsonResponse(404, """{"error":"Not found"}""")
            }
        } catch (e: Exception) {
            val msg = (e.message ?: "Error").replace("\"", "'")
            jsonResponse(500, """{"error":"$msg"}""")
        }
    }

    private fun jsonResponse(code: Int, json: String): Response {
        return newFixedLengthResponse(Response.Status.lookup(code) ?: Response.Status.OK, "application/json; charset=utf-8", json).apply {
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Access-Control-Allow-Headers", "Content-Type, X-Api-Key")
        }
    }

    private fun openImapStore(acc: JSONObject): Store {
        val props = Properties().apply {
            put("mail.store.protocol", "imaps")
            put("mail.imaps.host", acc.getString("imapHost"))
            put("mail.imaps.port", acc.optInt("imapPort", 993).toString())
            put("mail.imaps.ssl.enable", "true")
            if (acc.optBoolean("allowInsecureSsl", false)) {
                put("mail.imaps.ssl.trust", "*")
            }
        }
        val mailSession = Session.getInstance(props)
        val store = mailSession.getStore("imaps")
        store.connect(acc.getString("imapHost"), acc.getString("email"), acc.getString("password"))
        return store
    }

    private fun handleFolders(acc: JSONObject): JSONArray {
        val arr = JSONArray()
        openImapStore(acc).use { store ->
            for (f in store.defaultFolder.list("*")) {
                if ((f.type and Folder.HOLDS_MESSAGES) != 0) {
                    arr.put(JSONObject().apply {
                        put("id", f.fullName)
                        put("label", if (f.fullName.equals("INBOX", true)) "Входящие" else f.name)
                        put("flags", "")
                    })
                }
            }
        }
        return arr
    }

    private fun handleMessages(acc: JSONObject, folderName: String, limit: Int): JSONArray {
        val arr = JSONArray()
        val fmt = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())
        openImapStore(acc).use { store ->
            val folder = store.getFolder(folderName)
            folder.open(Folder.READ_ONLY)
            val total = folder.messageCount
            if (total > 0) {
                val start = maxOf(1, total - limit + 1)
                val msgs = folder.getMessages(start, total)
                val fp = FetchProfile().apply {
                    add(FetchProfile.Item.ENVELOPE)
                    add(FetchProfile.Item.FLAGS)
                    add(UIDFolder.FetchProfileItem.UID)
                }
                folder.fetch(msgs, fp)
                val uidFolder = folder as UIDFolder
                for (i in msgs.indices.reversed()) {
                    val m = msgs[i]
                    val fromAddr = (m.from?.firstOrNull() as? InternetAddress)
                    arr.put(JSONObject().apply {
                        put("uid", uidFolder.getUID(m))
                        put("accountId", acc.optString("id", ""))
                        put("accountLabel", acc.optString("label", acc.getString("email")))
                        put("accountColor", acc.optString("color", ""))
                        put("folder", folderName)
                        put("seen", m.isSet(Flags.Flag.SEEN))
                        put("fromName", fromAddr?.personal ?: "")
                        put("fromEmail", fromAddr?.address ?: "")
                        put("to", m.allRecipients?.joinToString(", ") ?: "")
                        put("subject", m.subject ?: "(Без темы)")
                        put("dateRaw", m.sentDate?.toString() ?: "")
                        put("dateIso", m.sentDate?.let { fmt.format(it) } ?: "")
                    })
                }
            }
            folder.close(false)
        }
        return arr
    }
    private fun handleSingleMessage(acc: JSONObject, folderName: String, uid: Long): JSONObject {
        val out = JSONObject()
        openImapStore(acc).use { store ->
            val folder = store.getFolder(folderName)
            folder.open(Folder.READ_WRITE)
            val uidFolder = folder as UIDFolder
            val msg = uidFolder.getMessageByUID(uid) ?: throw Exception("Письмо не найдено")
            msg.setFlag(Flags.Flag.SEEN, true)

            val textSb = StringBuilder()
            val htmlSb = StringBuilder()
            val attArr = JSONArray()

            fun walk(part: Part) {
                if (part.isMimeType("multipart/*")) {
                    val mp = part.content as Multipart
                    for (i in 0 until mp.count) walk(mp.getBodyPart(i))
                } else if (Part.ATTACHMENT.equals(part.disposition, true) || !part.fileName.isNullOrEmpty()) {
                    val bytes = part.inputStream.readBytes()
                    attArr.put(JSONObject().apply {
                        put("index", attArr.length())
                        put("filename", MimeUtility.decodeText(part.fileName ?: "file.bin"))
                        put("contentType", part.contentType)
                        put("size", bytes.size)
                        put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    })
                } else if (part.isMimeType("text/html")) {
                    htmlSb.append(part.content.toString())
                } else if (part.isMimeType("text/plain")) {
                    textSb.append(part.content.toString())
                }
            }
            walk(msg)

            out.put("uid", uid)
            out.put("accountId", acc.optString("id", ""))
            out.put("folder", folderName)
            out.put("headers", JSONObject().apply {
                put("message-id", msg.getHeader("Message-ID")?.firstOrNull() ?: "")
            })
            out.put("text", textSb.toString())
            out.put("html", htmlSb.toString())
            out.put("attachments", attArr)
            folder.close(false)
        }
        return out
    }

    private fun handleSend(acc: JSONObject, mail: JSONObject) {
        val props = Properties().apply {
            put("mail.smtp.host", acc.getString("smtpHost"))
            put("mail.smtp.port", acc.optInt("smtpPort", 465).toString())
            put("mail.smtp.auth", "true")
            put("mail.smtp.ssl.enable", "true")
            if (acc.optBoolean("allowInsecureSsl", false)) {
                put("mail.smtp.ssl.trust", "*")
            }
        }
        val session = Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication() = PasswordAuthentication(acc.getString("email"), acc.getString("password"))
        })
        val msg = MimeMessage(session).apply {
            val senderName = acc.optString("senderName", "")
            setFrom(if (senderName.isNotEmpty()) InternetAddress(acc.getString("email"), senderName, "UTF-8") else InternetAddress(acc.getString("email")))
            setRecipients(Message.RecipientType.TO, InternetAddress.parse(mail.getString("to")))
            setSubject(mail.optString("subject", "(Без темы)"), "UTF-8")
            val inReply = mail.optString("inReplyTo", "")
            if (inReply.isNotEmpty()) {
                setHeader("In-Reply-To", inReply)
                setHeader("References", inReply)
            }
            val mp = MimeMultipart()
            val textPart = MimeBodyPart().apply { setText(mail.optString("body", ""), "UTF-8") }
            mp.addBodyPart(textPart)

            val atts = mail.optJSONArray("attachments")
            if (atts != null) {
                for (i in 0 until atts.length()) {
                    val a = atts.getJSONObject(i)
                    val bytes = Base64.decode(a.getString("base64"), Base64.DEFAULT)
                    val attPart = MimeBodyPart().apply {
                        dataHandler = DataHandler(ByteArrayDataSource(bytes, "application/octet-stream"))
                        fileName = MimeUtility.encodeText(a.getString("filename"), "UTF-8", null)
                    }
                    mp.addBodyPart(attPart)
                }
            }
            setContent(mp)
        }
        Transport.send(msg)
    }
}
