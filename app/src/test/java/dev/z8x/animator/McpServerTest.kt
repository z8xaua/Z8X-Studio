package dev.z8x.animator

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.Base64
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/** Exercise the actual HTTP endpoint on an ephemeral loopback port. */
class McpServerTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var server: McpServer
    private lateinit var library: ClipLibrary
    private fun preset(rig: String, slug: String): Clip {
        val file = File("src/main/assets/presets/${rig}_$slug.json")
        return Clip.parse(JSONObject(file.readText()))
    }

    @Before fun start() {
        library = ClipLibrary(temp.root)
        server = McpServer(temp.root, ::preset, 0)
        server.start()
    }

    @After fun stop() = server.close()

    @Test fun liveEventsContainOnlyCommittedWritesAndFocusEditedJointAndTime() {
        val updates = java.util.concurrent.CopyOnWriteArrayList<McpChange>()
        server.onSaved = { updates.add(it) }
        call("create_sequence", """{"name":"Dance"}""")
        call("add_keyframe", """{"name":"Dance","time":0,"poses":{"RightUpperArm":{"rotation":[5,0,0]}}}""")
        call("edit_keyframe", """{"name":"Dance","time":0,"new_time":0.08,"poses":{"RightUpperArm":{"rotation":[20,0,0]}}}""")
        call("edit_keyframe", """{"name":"Dance","time":1,"new_time":2}""", true)
        call("add_marker", """{"name":"Dance","time":0.08,"event":"Impact"}""")
        call("get_sequence", """{"name":"Dance"}""")
        call("list_sequences", "{}")
        call("export_luau", """{"name":"Dance"}""")
        assertEquals(4, updates.size)
        assertEquals(listOf(null, 0.0, .08, .08), updates.map { it.time })
        assertEquals("RightUpperArm", updates[2].joint)
        assertTrue("RightUpperArm" in updates[2].action)
        assertEquals(library.load("Dance"), updates.last().clip)
        call("generate_walk_cycle", """{"name":"Walk R15"}""")
        val imported = preset("R15", "walk").copy(name = "Imported walk")
        call("import_json", rpcObject("name" to imported.name, "sequence" to imported.toJson()).toString())
        assertEquals(6, updates.size)
        assertEquals(imported, updates.last().clip)
        assertEquals("Walk R15", updates[4].clip.name)
    }

    private fun call(tool: String, args: String, expectError: Boolean = false): JSONObject {
        val message = rpcObject("jsonrpc" to "2.0", "id" to "id1", "method" to "tools/call",
            "params" to rpcObject("name" to tool, "arguments" to JSONObject(args)))
        val data = message.toString().toByteArray()
        val http = connection()
        try {
            http.connectTimeout = 3000
            http.readTimeout = 5000
            http.doOutput = true
            http.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            http.setFixedLengthStreamingMode(data.size)
            http.outputStream.use { it.write(data) }
            val response = http.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            assertEquals("id1", response.getString("id"))
            val result = response.getJSONObject("result")
            assertEquals(result.toString(), expectError, result.getBoolean("isError"))
            return if (expectError) result else result.getJSONObject("structuredContent")
        } finally { http.disconnect() }
    }

    private fun connection() = URL("http://127.0.0.1:${server.port}/mcp").openConnection(Proxy.NO_PROXY) as HttpURLConnection

    @Test fun editorConnectsThroughMcpAndLibraryPersistsAcrossRestart() {
        val client = BridgeClient { connection() }
        val clip = Clip("Wave", "R6", listOf(Key(0.0, mapOf("Head" to Pose()), markers = listOf(Marker("Hi", "مرحبا")))))
        client.save(clip, false)
        assertEquals(clip, library.load("Wave"))
        assertThrows(IOException::class.java) { client.save(clip, false) }
        client.save(clip.copy(loop = true), true)
        server.close()
        start()
        assertEquals(listOf(RemoteClip("Wave", "R6", 0.0, 1)), client.list())
        assertEquals(clip.copy(loop = true), client.load("Wave"))
        assertEquals(clip.copy(loop = true), Clip.parse(call("export_json", """{"name":"Wave"}""").getJSONObject("sequence")))
    }

    @Test fun liveEditingFollowsR6AndR15ClipsWithoutRetargetingEither() {
        val walk = preset("R15", "walk")
        val state = EditorState(walk)
        val latest = java.util.concurrent.LinkedBlockingQueue<McpChange>()
        server.onSaved = { latest.add(it) }
        call("create_sequence", """{"name":"Reach","rig":"R6"}""")
        state.receive(latest.remove())
        assertEquals("R6", state.clip.rig)
        call("add_keyframe", """{"name":"Reach","time":0.33,"poses":{"Right Arm":{"rotation":[80,4,-5]}}}""")
        val change = latest.remove()
        assertEquals("Right Arm", change.joint)
        state.receive(change)
        assertEquals(.33, state.time, 0.0)
        assertEquals(Pose(Vec(80f, 4f, -5f)), state.frame!!.poses["Right Arm"])
        call("import_json", rpcObject("name" to walk.name, "sequence" to walk.toJson()).toString())
        state.receive(latest.remove())
        assertEquals(walk, state.clip)
        state.undo()
        assertEquals(library.load("Reach"), state.clip)
        assertEquals(walk, library.load(walk.name))
        assertTrue(latest.isEmpty())
    }

    @Test fun presetsCoverAllRigsAndRespectExistingKeys() {
        for (rig in listOf("R6", "R15")) {
            for (slug in listOf("idle", "walk", "run", "aim_idle", "fire_shot", "reload_mag", "equip_weapon")) {
                val cycle = slug in listOf("walk", "run", "idle")
                val tool = if (cycle) "generate_${slug}_cycle" else "generate_shooter_preset"
                val name = "${rig}_$slug"
                val args = rpcObject("name" to name, "rig" to rig, "duration" to 1.75)
                if (!cycle) args.put("preset", slug)
                call(tool, args.toString())
                val clip = library.load(name)
                assertEquals(rig, clip.rig)
                assertEquals(1.75, clip.duration, 0.0)
                assertEquals(preset(rig, slug).frames.flatMap { it.markers }, clip.frames.flatMap { it.markers })
                assertEquals(cycle || slug == "aim_idle", clip.loop)
                call(tool, args.toString(), true)
                call(tool, args.put("replace", true).toString())
            }
        }
        call("generate_walk_cycle", """{"name":"Test","footsteps":false}""")
        assertTrue(library.load("Test").frames.flatMap { it.markers }.isEmpty())
        assertEquals(15, library.list().size)
    }

    @Test fun keyAndMarkerEditsAreValidatedAndMergedAtomically() {
        call("create_sequence", """{"name":"Test","rig":"R6"}""")
        call("edit_sequence", """{"name":"Test","fps":30,"priority":"Action"}""")
        val insert = """{"name":"Test","time":0,"label":"Ready","poses":{"Left Arm":{"position":[1,2,3]}}}"""
        call("add_keyframe", insert)
        call("add_keyframe", insert, true)
        call("edit_keyframe", """{"name":"Test","time":0,"new_time":0.25,"poses":{"Left Arm":{"rotation":[25,10,0]}},
            "markers":[{"name":"Start"}],"easing_style":"Bounce"}""")
        call("add_marker", """{"name":"Test","time":0.25,"event":"Fire","value":"one"}""")
        call("edit_marker", """{"name":"Test","time":0.25,"index":1,"value":"two"}""")
        call("delete_marker", """{"name":"Test","time":0.25,"index":0}""")
        val expected = Key(0.25, mapOf("Left Arm" to Pose(Vec(25f, 10f, 0f), Vec(1f, 2f, 3f))),
            "Ready", listOf(Marker("Fire", "two")), "Bounce")
        val actual = Clip.parse(call("get_sequence", """{"name":"Test","time":0.25}"""))
        assertEquals(Clip("Test", "R6", listOf(expected), priority = "Action", fps = 30), actual)
        call("edit_keyframe", """{"name":"Test","time":0.25,"poses":{"LeftHand":{"rotation":[1,2,3]}}}""", true)
        call("delete_marker", """{"name":"Test","time":0.25,"index":1}""", true)
        call("edit_keyframe", """{"name":"Test","time":0.25,"markers":[{"name":""}]}""", true)
        call("delete_keyframe", """{"name":"Test","time":"0.25"}""", true)
        assertEquals(actual, library.load("Test"))
        call("delete_keyframe", """{"name":"Test","time":0.25}""")
        assertTrue(library.load("Test").frames.isEmpty())
    }

    @Test fun exportsAreReturnedToTheClientAndCannotEscapeLibrary() {
        for (name in listOf("Walk", "Jog")) library.save(preset("R6", "walk").copy(name = name))
        val code = call("export_luau", """{"name":"Walk"}""").getString("code")
        assertEquals(luau(library.load("Walk")), code)
        val archive = call("export_zip", """{"names":["Walk","Jog"],"bundle_name":"Cycles"}""")
        assertEquals("Cycles.zip", archive.getString("filename"))
        ZipInputStream(Base64.getDecoder().decode(archive.getString("base64")).inputStream()).use { zip ->
            assertEquals("Walk.luau", zip.nextEntry.name)
            assertEquals(code, String(zip.readBytes()))
            assertEquals("Jog.luau", zip.nextEntry.name)
        }
        val scripts = call("batch_export", """{"names":["Walk","Jog"]}""").getJSONArray("files")
        assertEquals(2, scripts.length())
        call("create_sequence", """{"name":"../escape"}""", true)
        call("export_zip", """{"names":["../escape"]}""", true)
        call("import_json", """{"name":"Walk","replace":"true","sequence":{"frames":[]}}""", true)
        call("generate_shooter_preset", """{"name":"Walk","preset":"../run","replace":true}""", true)
        assertThrows(IllegalArgumentException::class.java) { library.load("../escape") }
    }

    @Test fun concurrentEditsKeepEveryEvent() {
        val observed = java.util.concurrent.CopyOnWriteArrayList<Int>()
        server.onSaved = { observed.add(it.clip.frames.single().markers.size) }
        library.save(Clip("Anim", "R15", listOf(Key(0.0, mapOf("Head" to Pose())))))
        val pool = Executors.newFixedThreadPool(4)
        try {
            (1..12).map { i -> pool.submit { call("add_marker", """{"name":"Anim","time":0,"event":"E$i"}""") } }.forEach { it.get() }
        } finally { pool.shutdownNow() }
        assertEquals((1..12).toList(), observed)
        assertEquals((1..12).map { "E$it" }.toSet(), library.load("Anim").frames.single().markers.map { it.name }.toSet())
    }

    @Test fun transportChecksHostOriginLengthsProtocolAndStop() {
        fun exchange(extra: String, body: String = "{}", host: String = "127.0.0.1:${server.port}") =
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 3000
                val request = "POST /mcp HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\n$extra\r\n\r\n$body"
                socket.getOutputStream().write(request.toByteArray())
                socket.getInputStream().bufferedReader().readText()
            }
        assertTrue(exchange("Content-Length: 2", host = "example.com").contains("403 Forbidden"))
        assertTrue(exchange("Content-Length: 2\r\nOrigin: https://example.com").contains("403 Forbidden"))
        assertTrue(exchange("Content-Length: 2\r\nMCP-Protocol-Version: nope").contains("400 Bad Request"))
        assertTrue(exchange("Content-Length: 1048577", "").contains("413 Payload Too Large"))
        assertTrue(exchange("Content-Length: 1", "{").contains("-32700"))
        val notify = """{"jsonrpc":"2.0","method":"tools/call","params":{"name":"create_sequence","arguments":{"name":"Bad"}}}"""
        assertTrue(exchange("Content-Length: ${notify.length}", notify).contains("202 Accepted"))
        assertTrue(library.list().isEmpty())
        assertThrows(BindException::class.java) { McpServer(temp.root, ::preset, server.port).start() }
        server.close()
        assertThrows(IOException::class.java) { connection().inputStream.close() }
    }
}
