package com.briqt.moke.terminal

import com.briqt.moke.data.normalizeKeyPem
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

/**
 * Records what the JVM key implementation returns for every case in `keys/corpus/cases.json`
 * into `app/build/keys-golden-raw.json`. Copy into the unit test tree of the commit whose
 * behaviour is to be recorded and run it alone.
 */
class SshKeysGoldenFreeze {
    private fun res(path: String) = checkNotNull(javaClass.getResource(path)) { path }.readBytes().toString(Charsets.UTF_8)

    @Test
    fun freeze() {
        val manifest = JSONObject(res("/keys/corpus/cases.json"))
        val cases = JSONArray()
        val m = manifest.getJSONArray("cases")
        for (i in 0 until m.length()) {
            val c = m.getJSONObject(i)
            val file = c.getString("file")
            val pass = c.getString("passphrase")
            val comment = if (c.isNull("comment")) null else c.getString("comment")
            val pem = res("/keys/corpus/$file")
            val r = JSONObject()
            when (val parsed = SshKeys.inspectPrivateKey(pem, pass, commentOverride = comment)) {
                is KeyParseResult.Invalid -> r.put("error", parsed.error.name)
                is KeyParseResult.Ok -> {
                    val k = parsed.key
                    r.put("publicKey", k.publicKey)
                    r.put("fingerprint", k.fingerprint)
                    r.put("algorithmLabel", k.algorithmLabel)
                    r.put("comment", k.comment)
                    r.put("withFallback", SshKeys.withCommentIfBlank(k, " fall\u0007back "))
                    r.put("pemIsNormalizedInput", k.privateKeyPem == normalizeKeyPem(pem))
                    r.put("passphraseEchoed", k.passphrase == pass)
                }
            }
            cases.put(JSONObject().put("file", file).put("passphrase", pass).put("comment", comment ?: JSONObject.NULL).put("result", r))
        }
        val files = JSONArray()
        val fl = manifest.getJSONArray("files")
        for (i in 0 until fl.length()) {
            val pem = res("/keys/corpus/${fl.getString(i)}")
            files.put(JSONObject().put("file", fl.getString(i)).put("encrypted", SshKeys.isEncryptedPrivateKey(pem)).put("kind", SshKeys.guessKeyKindLabel(pem)))
        }
        val comments = JSONArray()
        val cl = manifest.optJSONArray("comments") ?: JSONArray()
        for (i in 0 until cl.length()) {
            comments.put(JSONObject().put("input", cl.getString(i)).put("sanitized", SshKeys.sanitizeComment(cl.getString(i))))
        }
        File("build/keys-golden-raw.json").writeText(JSONObject().put("cases", cases).put("files", files).put("comments", comments).toString(1))
    }
}
