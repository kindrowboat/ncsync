package town.kind.ncsync.engine

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BulkUploadTest {
    private lateinit var nc: FakeNextcloud
    private lateinit var dir: File

    @BeforeTest fun start() { nc = FakeNextcloud(); dir = Files.createTempDirectory("ncsync-bulk").toFile() }
    @AfterTest fun stop() { nc.close(); dir.deleteRecursively() }

    private fun local(name: String, text: String) = File(dir, name).apply { parentFile.mkdirs(); writeText(text) }
    private fun transfers(bulk: Boolean = true, batchFiles: Int = 100, fileMax: Long = 1024) =
        Transfers(nc.dav(), chunkingV2 = false, bulkUpload = bulk, bulkBatchFiles = batchFiles, bulkFileMax = fileMax)

    @Test fun smallNewFilesGoInOneRequest() {
        nc.mkdir("notes")
        val files = listOf("a.md" to local("a.md", "A"), "notes/ü b.md" to local("b.md", "Bee"), "notes/c.md" to local("c.md", "C"))
        val res = transfers().uploadNew(files)
        assertEquals(listOf("A", "Bee", "C"), files.map { nc.text(it.first) })
        val posts = nc.requests.filter { it.method == "POST" }
        assertEquals(1, posts.size)
        assertEquals(0, nc.requests.count { it.method == "PUT" })
        // One listing per folder written into, then the POST.
        assertEquals(listOf("PROPFIND", "PROPFIND", "POST"), nc.requests.map { it.method })
        for ((rel, _) in files) {
            val r = res.getValue(rel).getOrThrow()
            assertEquals(nc.nodes[rel]!!.etag, r.etag)
            assertEquals(nc.nodes[rel]!!.fileId, r.fileId)
        }
        assertEquals((files[0].second.lastModified() / 1000) * 1000, nc.nodes["a.md"]!!.mtime)
    }

    @Test fun somethingAlreadyThereIsAConflictNotAnOverwrite() {
        nc.putFile("a.md", "theirs")
        val res = transfers().uploadNew(listOf("a.md" to local("a.md", "mine"), "b.md" to local("b.md", "B")))
        assertIs<PreconditionFailed>(res.getValue("a.md").exceptionOrNull())
        assertEquals("theirs", nc.text("a.md"))
        assertEquals("B", nc.text("b.md"))
    }

    @Test fun batchesAreCappedAndBigFilesUsePut() {
        val files = (1..5).map { "f$it.md" to local("f$it.md", "x$it") } + ("big.bin" to local("big.bin", "y".repeat(2000)))
        val res = transfers(batchFiles = 2).uploadNew(files)
        assertTrue(res.values.all { it.isSuccess })
        assertEquals(3, nc.requests.count { it.method == "POST" })
        val put = nc.requests.single { it.method == "PUT" }
        assertTrue(put.requestUrl!!.encodedPath.endsWith("/big.bin"))
        assertEquals("*", put.getHeader("If-None-Match"))
    }

    @Test fun whatTheBulkReplyDoesNotConfirmIsSentByPut() {
        // The folder vanishes between the listing and the POST: the bulk reply says error, PUT then gets a 409.
        nc.mkdir("gone")
        val t = transfers()
        nc.server.dispatcher.let { inner ->
            nc.server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    if (request.method == "POST") synchronized(nc) { nc.nodes.remove("gone") }
                    return inner.dispatch(request)
                }
            }
        }
        val res = t.uploadNew(listOf("gone/a.md" to local("a.md", "A"), "b.md" to local("b.md", "B")))
        assertEquals("B", nc.text("b.md"))
        assertEquals(409, (res.getValue("gone/a.md").exceptionOrNull() as DavException).status)
        assertEquals(1, nc.requests.count { it.method == "PUT" })
    }

    @Test fun withoutBulkEveryFileIsAPut() {
        transfers(bulk = false).uploadNew(listOf("a.md" to local("a.md", "A"), "b.md" to local("b.md", "B")))
        assertEquals(listOf("PUT", "PUT"), nc.requests.map { it.method })
    }
}
