package dev.z8x.animator

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AvatarApiTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun oneAppearanceWorksOnBothRigsAfterAnOfflineRestore() {
        val cache = AvatarCache(temp.newFolder())
        val body = joints("R15").withIndex().associate { it.value to (it.index + 1000) }
        val outfit = AvatarData(body, byteArrayOf(11), byteArrayOf(12))
        cache.write("Player", outfit)
        val restored = cache.read("player")!!
        val colors = restored.previewColors()
        assertEquals((joints("R15") + joints("R6")).toSet(), colors.keys)
        assertEquals(body, colors.filterKeys { it in joints("R15") })
        assertEquals(body["Head"], colors["Head"])
        assertEquals(body["UpperTorso"], colors["Torso"])
        for (side in listOf("Left", "Right")) {
            assertEquals(body[side + "UpperArm"], colors[side + " Arm"])
            assertEquals(body[side + "UpperLeg"], colors[side + " Leg"])
        }
        assertArrayEquals(outfit.shirt, restored.shirt)
        assertArrayEquals(outfit.pants, restored.pants)
    }

    @Test fun usernameAndAvatarModelExpandColorsAndSelectOnlyClassicClothes() {
        val api = AvatarApi { url, key ->
            assertNull(key)
            assertEquals("https://raspy-salad-1789.aymanamed04.workers.dev/?username=TestUser", url)
            """{"user":{"id":1},"avatar":{"bodyColors":{"headColorId":194,"torsoColorId":23,
                "leftArmColorId":26,"rightArmColorId":1017,"leftLegColorId":226,
                "rightLegColorId":102},"assets":[{"id":121352986425471,"assetType":{"id":11}},
                {"id":278,"assetType":{"id":12}},{"id":202,"assetType":{"id":67}}]}}""".toByteArray()
        }
        val result = api.lookup("TestUser")
        assertEquals(joints("R15").toSet(), result.colors.keys)
        assertEquals(0xa3a2a5, result.colors.getValue("Head"))
        assertEquals(0x0d69ac, result.colors.getValue("LowerTorso"))
        assertEquals(0x1b2a35, result.colors.getValue("LeftHand"))
        assertEquals(0xffaf00, result.colors.getValue("RightUpperArm"))
        assertEquals(0xfdea8d, result.colors.getValue("LeftLowerLeg"))
        assertEquals(0x6e99ca, result.colors.getValue("RightFoot"))
        assertEquals(121352986425471L, result.shirt)
        assertEquals(278L, result.pants)
    }

    @Test fun loadsAColorPaletteWithoutClothing() {
        val api = AvatarApi { url, _ ->
            when {
                url.endsWith("?username=TestUser") ->
                    """{"avatarModel":{"bodyColors":{"headColor":"000001","torsoColor":"000002",
                        "leftArmColor":"000003","rightArmColor":"000004","leftLegColor":"000005",
                        "rightLegColor":"000006"}}}"""
                else -> error("Unexpected request")
            }.toByteArray()
        }
        val model = api.lookup("TestUser")
        assertEquals(6, model.colors.getValue("RightFoot"))
        assertNull(model.shirt)
        assertNull(model.pants)
    }

    @Test fun rejectsUnknownUsersAndInvalidNames() {
        val empty = AvatarApi { _, _ -> """{"error":"User not found"}""".toByteArray() }
        assertThrows(UnknownAvatar::class.java) { empty.lookup("Missing") }
        assertThrows(IllegalArgumentException::class.java) { empty.lookup("name/invalid") }
    }

    @Test fun publicThumbnailsArePreviewsOnlyAndMatchByAssetId() {
        val api = AvatarApi { url, key ->
            assertNull(key)
            when {
                url.startsWith("https://thumbnails.roblox.com/v1/assets?assetIds=111,112&") ->
                    """{"data":[{"targetId":112,"state":"Pending"},
                        {"targetId":111,"state":"Completed","imageUrl":"https://t2.rbxcdn.com/shirt"}]}"""
                url == "https://t2.rbxcdn.com/shirt" -> "thumbnail"
                else -> error("Unexpected request")
            }.toByteArray()
        }
        val result = api.previews(AvatarProfile(emptyMap(), 111L, 112L))
        assertArrayEquals("thumbnail".toByteArray(), result[111L])
        assertNull(result[112L])
    }

    @Test fun unavailableThumbnailDoesNotSuppressTheSecondGarment() {
        val api = AvatarApi { url, key ->
            assertNull(key)
            when {
                url.startsWith("https://thumbnails.roblox.com/v1/assets?") ->
                    """{"data":[{"targetId":111,"state":"Completed","imageUrl":"https://t2.rbxcdn.com/a"},
                        {"targetId":112,"state":"Completed","imageUrl":"https://t2.rbxcdn.com/b"}]}"""
                url.endsWith("/a") -> throw java.io.IOException("Missing thumbnail")
                url.endsWith("/b") -> "second"
                else -> error("Unexpected request")
            }.toByteArray()
        }
        val result = api.previews(AvatarProfile(emptyMap(), 111L, 112L))
        assertNull(result[111L])
        assertArrayEquals("second".toByteArray(), result[112L])
    }

    @Test fun keylessClothingRoutesGarmentAndTextureIdsThroughWorker() {
        val worker = "https://raspy-salad-1789.aymanamed04.workers.dev/?assetId="
        val png = byteArrayOf(-119, 80, 78, 71)
        val api = AvatarApi { url, key ->
            assertNull(key)
            when (url) {
                worker + "11" -> """{"location":"https://assetdelivery.rbxcdn.com/shirt"}""".toByteArray()
                "https://assetdelivery.rbxcdn.com/shirt" ->
                    """<Content name="ShirtTemplate"><url>rbxassetid://121</url></Content>""".toByteArray()
                worker + "121", worker + "12" -> png
                else -> error("Unexpected request $url")
            }
        }
        val result = api.clothes(AvatarProfile(emptyMap(), 11, 12)) { it.contentEquals(png) }
        assertArrayEquals(png, result.shirt)
        assertArrayEquals(png, result.pants)
    }

    @Test fun failedWorkerDoesNotSilentlySwitchToDirectAssetDelivery() {
        val api = AvatarApi { url, key ->
            assertNull(key)
            assertEquals("https://raspy-salad-1789.aymanamed04.workers.dev/?assetId=11", url)
            throw java.io.IOException("403")
        }
        assertThrows(java.io.IOException::class.java) {
            api.clothes(AvatarProfile(emptyMap(), 11, null), " ") { true }
        }
    }

    @Test fun authorizedClassicClothingFollowsOnlyTemplateIdsAndKeepsKeyOffCdn() {
        val api = AvatarApi { url, key ->
            val id = url.substringAfterLast('/')
            if (url.startsWith("https://apis.roblox.com/asset-delivery-api/v1/assetId/")) {
                assertEquals("one-use", key)
                """{"location":"https://assetdelivery.rbxcdn.com/$id"}"""
            } else {
                assertNull(key)
                when (url) {
                    "https://assetdelivery.rbxcdn.com/11" ->
                        """<Content name="ShirtTemplate"><url>http://www.roblox.com/asset/?id=121</url></Content>"""
                    "https://assetdelivery.rbxcdn.com/12" ->
                        """<Content name="PantsTemplate"><uri>rbxassetid://122</uri></Content>"""
                    "https://assetdelivery.rbxcdn.com/121", "https://assetdelivery.rbxcdn.com/122" -> id
                    else -> error("Unexpected request")
                }
            }.toByteArray()
        }
        val result = api.clothes(AvatarProfile(emptyMap(), 11, 12), "one-use") { it.size == 3 }
        assertArrayEquals("121".toByteArray(), result.shirt)
        assertArrayEquals("122".toByteArray(), result.pants)
    }

    @Test fun handlesDirectAuthorizedAssetStreams() {
        val api = AvatarApi { url, key ->
            assertEquals("one-use", key)
            when (url.substringAfterLast('/')) {
                "11" -> """<Content name="ShirtTemplate"><url>rbxassetid://222</url></Content>""".toByteArray()
                "222" -> byteArrayOf(-119, 80, 78, 71)
                else -> error("Unexpected request")
            }
        }
        val png = byteArrayOf(-119, 80, 78, 71)
        val appearance = api.clothes(AvatarProfile(emptyMap(), 11, null), "one-use") { it.contentEquals(png) }
        assertArrayEquals(png, appearance.shirt)
    }

    @Test fun rejectsUnexpectedDownloadDestinations() {
        for (url in listOf("https://evil.invalid/", "http://t.rbxcdn.com/a", "https://t.rbxcdn.com.evil.invalid/")) {
            val api = AvatarApi { _, _ -> """{"location":"$url"}""".toByteArray() }
            assertThrows(IllegalArgumentException::class.java) {
                api.clothes(AvatarProfile(emptyMap(), 11L, null), "one-use") { true }
            }
        }
    }

    @Test fun localPngImportsAreBounded() {
        val data = ByteArray(MAX_TEMPLATE_BYTES)
        assertArrayEquals(data, readTemplate(data.inputStream()))
        assertThrows(IllegalArgumentException::class.java) { readTemplate((data + 1.toByte()).inputStream()) }
    }

    @Test fun offlineSnapshotsAreBoundedAndBadDataDoesNotReplaceTheSavedCopy() {
        val dir = temp.newFolder()
        val cache = AvatarCache(dir)
        val data = AvatarData(joints("R15").associateWith { 0x123456 }, byteArrayOf(1, 2), null)
        cache.write("User", data)
        assertThrows(IllegalArgumentException::class.java) {
            cache.write("USER", data.copy(shirt = ByteArray(MAX_TEMPLATE_BYTES + 1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            cache.write("USER", data.copy(colors = data.colors + ("Head" to -1)))
        }
        val restored = cache.read("user")!!
        assertEquals(data.colors, restored.colors)
        assertArrayEquals(data.shirt, restored.shirt)
        assertNull(restored.pants)
        dir.listFiles()!!.single().writeBytes(byteArrayOf(2, 3, 4))
        assertNull(cache.read("User"))
        repeat(6) { cache.write("Avatar$it", data) }
        assertEquals(4, dir.listFiles()!!.size)
        assertArrayEquals(data.shirt, cache.read("Avatar5")!!.shirt)
    }
}
