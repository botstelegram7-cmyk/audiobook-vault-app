package dev.serena.vault.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.isVisible
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.ActivityReadBinding
import dev.serena.vault.net.Api
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * The reader.
 *
 * Real, not faked: EPUB books are read chapter-by-chapter from the backend's
 * ``/read`` proxy (the bot renders each spine entry to a standalone HTML page);
 * PDF books are fetched once and handed to the system PDF reader.  A book that
 * can't be read online answers with an honest state (415 not readable, 422
 * unparseable, 503 temporarily unreachable) - never a fake page.
 *
 * The rendered chapter carries no "N of M" marker, and the bot clamps an
 * out-of-range chapter to the last one, so the end of the book is detected
 * client-side: when "next" returns content identical to the current chapter,
 * we are on the final chapter.
 */
class ReadActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReadBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val api get() = VaultApp.instance.api
    private val prefs get() = VaultApp.instance.prefs

    private var fid = ""
    private var isPdf = false
    private var loading = false

    // EPUB state
    private var chapter = 0
    private var currentHtml: String? = null
    private var isLast = false
    private var pdfFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReadBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.hide()

        fid = intent.getStringExtra(EXTRA_FID).orEmpty()
        isPdf = intent.getBooleanExtra(EXTRA_IS_PDF, false)
        binding.readTitle.text = intent.getStringExtra(EXTRA_TITLE).orEmpty()

        binding.readBack.setOnClickListener { finish() }
        binding.readRetry.setOnClickListener {
            binding.readError.isVisible = false
            if (isPdf) loadPdf() else loadChapter(chapter, isNext = false)
        }
        binding.readPrev.setOnClickListener { if (chapter > 0) loadChapter(chapter - 1, isNext = false) }
        binding.readNext.setOnClickListener { if (!isLast) loadChapter(chapter + 1, isNext = true) }

        setupWeb()

        if (fid.isBlank()) {
            showFatal(getString(R.string.read_fatal))
        } else if (isPdf) {
            binding.readNav.isVisible = false
            loadPdf()
        } else {
            chapter = prefs.readChapter(fid).coerceAtLeast(0)
            loadChapter(chapter, isNext = false)
        }
    }

    private fun setupWeb() {
        binding.readWeb.settings.apply {
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            javaScriptEnabled = false // chapters are static, script-free HTML
            // the user's "Text size" setting (Reading → Text size)
            textZoom = prefs.readerZoomPercent.coerceIn(60, 200)
        }
    }

    private fun loadChapter(target: Int, isNext: Boolean) {
        if (loading) return
        loading = true
        binding.readWeb.isVisible = true
        showProgress(true)
        scope.launch {
            try {
                val html = api.readerHtml(fid, target)
                // "next" returned the same content -> the bot clamped us to the
                // final chapter (out-of-range chapters re-render the last one).
                if (isNext && target == chapter + 1 && html == currentHtml) {
                    isLast = true
                    updateNav()
                    Toast.makeText(this@ReadActivity, R.string.read_last_chapter, Toast.LENGTH_SHORT)
                        .show()
                    return@launch
                }
                chapter = target
                currentHtml = html
                isLast = false
                binding.readWeb.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
                prefs.setReadChapter(fid, target)
                // keep the home "Continue Reading" shelf honest
                prefs.addReadEntry(fid, target)
                updateLabel()
                updateNav()
            } catch (e: Api.ReadError) {
                showFatal(readErrorMessage(e.httpCode))
            } catch (e: Exception) {
                showFatal(getString(R.string.read_error_network))
            } finally {
                loading = false
                showProgress(false)
            }
        }
    }

    private fun loadPdf() {
        showProgress(true)
        scope.launch {
            try {
                val bytes = api.readerPdfBytes(fid)
                if (bytes.isEmpty()) throw Exception("empty")
                val dir = File(cacheDir, "pdfs").apply { mkdirs() }
                val file = File(dir, sanitize(fid) + ".pdf")
                file.writeBytes(bytes)
                pdfFile = file
                openPdf(file)
            } catch (e: Api.ReadError) {
                showFatal(readErrorMessage(e.httpCode))
            } catch (e: Exception) {
                showFatal(getString(R.string.read_error_network))
            } finally {
                showProgress(false)
            }
        }
    }

    private fun openPdf(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (intent.resolveActivity(packageManager) != null) {
            startActivity(intent)
            binding.readError.isVisible = true
            binding.readErrorMsg.setText(R.string.read_opened)
            binding.readRetry.setText(R.string.read_reopen)
        } else {
            showFatal(getString(R.string.read_no_pdf_app))
        }
    }

    private fun readErrorMessage(code: Int): String =
        when (code) {
            404 -> getString(R.string.read_error_not_found)
            415 -> getString(R.string.read_error_not_readable)
            422 -> getString(R.string.read_error_unparseable)
            503 -> getString(R.string.read_error_unavailable)
            else -> getString(R.string.read_error_generic)
        }

    private fun showProgress(show: Boolean) {
        if (binding.readProgress.isVisible != show) binding.readProgress.isVisible = show
    }

    private fun showFatal(message: String) {
        binding.readWeb.isVisible = false
        binding.readProgress.isVisible = false
        binding.readNav.isVisible = false
        binding.readErrorMsg.text = message
        binding.readRetry.setText(R.string.player_error_retry)
        binding.readError.isVisible = true
    }

    private fun updateLabel() {
        binding.readChapterLabel.text = getString(R.string.read_chapter, chapter + 1)
    }

    private fun updateNav() {
        binding.readNav.isVisible = !isPdf
        binding.readPrev.isEnabled = chapter > 0
        binding.readNext.isEnabled = !isLast
    }

    private fun sanitize(s: String): String =
        s.map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")

    override fun onDestroy() {
        scope.cancel()
        // Leave the cached PDF in place: the system reader may still be using
        // it.  cacheDir is reclaimed by the OS under storage pressure.
        super.onDestroy()
    }

    companion object {
        const val EXTRA_FID = "extra_fid"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_IS_PDF = "extra_is_pdf"

        fun open(context: android.content.Context, fid: String, title: String, isPdf: Boolean) {
            context.startActivity(
                Intent(context, ReadActivity::class.java)
                    .putExtra(EXTRA_FID, fid)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_IS_PDF, isPdf)
            )
        }
    }
}
