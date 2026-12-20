package com.teyvat.companion

import com.teyvat.companion.core.network.NetworkClient
import com.teyvat.companion.data.api.GachaAuthParams
import com.teyvat.companion.data.api.GachaService
import com.teyvat.companion.data.api.PassportService
import com.teyvat.companion.data.db.AccountDao
import com.teyvat.companion.data.db.AccountEntity
import com.teyvat.companion.data.db.GachaDao
import com.teyvat.companion.data.db.GachaItemEntity
import com.teyvat.companion.data.repository.GachaRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GachaSyncMockServerTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private class FakeGachaDao(initial: List<GachaItemEntity> = emptyList()) : GachaDao {
        val store = linkedMapOf<Pair<String, String>, GachaItemEntity>()
        private val flow = MutableStateFlow<List<GachaItemEntity>>(emptyList())

        init {
            initial.forEach { store[it.uid to it.id] = it }
            flow.value = store.values.sortedByDescending { it.id }
        }

        override fun observeByUid(uid: String): Flow<List<GachaItemEntity>> = flow
        override suspend fun getByUid(uid: String): List<GachaItemEntity> =
            store.values.filter { it.uid == uid }.sortedByDescending { it.id }

        override suspend fun getLatestId(uid: String, uigfType: String): String? =
            store.values
                .filter { it.uid == uid && it.uigfGachaType == uigfType }
                .maxByOrNull { it.id.toLongOrNull() ?: 0L }
                ?.id

        override suspend fun insertIgnore(items: List<GachaItemEntity>): List<Long> {
            val res = items.mapIndexed { idx, item ->
                val key = item.uid to item.id
                if (store.containsKey(key)) -1L else {
                    store[key] = item
                    idx.toLong() + 1L
                }
            }
            flow.value = store.values.sortedByDescending { it.id }
            return res
        }

        override suspend fun deleteByUid(uid: String) {
            store.keys.removeAll { it.first == uid }
        }
    }

    private class FakeAccountDao : AccountDao {
        val accounts = linkedMapOf<String, AccountEntity>()
        private val listFlow = MutableStateFlow<List<AccountEntity>>(emptyList())
        private val activeFlow = MutableStateFlow<AccountEntity?>(null)

        override fun observeAccounts(): Flow<List<AccountEntity>> = listFlow
        override fun observeActiveAccount(): Flow<AccountEntity?> = activeFlow
        override suspend fun getActiveAccount(): AccountEntity? = activeFlow.value
        override suspend fun getAccount(uid: String): AccountEntity? = accounts[uid]
        override suspend fun upsert(account: AccountEntity) {
            accounts[account.uid] = account
            listFlow.value = accounts.values.toList()
            if (account.isActive) activeFlow.value = account
        }
        override suspend fun clearActive() {}
        override suspend fun markActive(uid: String) {}
        override suspend fun updateEnkaRefreshAt(uid: String, nextAt: Long) {}
        override suspend fun deleteAccount(uid: String) { accounts.remove(uid) }
    }

    @Test
    fun paginatesAndStopsIncrementallyAtLatestLocalId() = runTest {
        // Banner 301 has latest local ID = 2000
        val existing = listOf(
            GachaItemEntity(
                uid = "100000001",
                id = "2000",
                gachaType = "301",
                uigfGachaType = "301",
                name = "旧记录",
                itemType = "武器",
                rankType = 3,
                time = "2026-11-01 00:00:00"
            )
        )
        val gachaDao = FakeGachaDao(existing)
        val accountDao = FakeAccountDao()

        // Page 1 for 301: 20 items (IDs 2025 down to 2006) -> triggers page 2 with end_id=2006
        val page1Items = (2025 downTo 2006).joinToString(",") { id ->
            """{"uid":"100000001","gacha_type":"301","item_id":"","count":"1","time":"2026-12-01 10:00:00","name":"物品$id","lang":"zh-cn","item_type":"武器","rank_type":"3","id":"$id"}"""
        }
        // Page 2 for 301: IDs 2005..2000 (hits local 2000, stops!)
        val page2Items = (2005 downTo 2000).joinToString(",") { id ->
            """{"uid":"100000001","gacha_type":"301","item_id":"","count":"1","time":"2026-11-15 10:00:00","name":"物品$id","lang":"zh-cn","item_type":"武器","rank_type":"3","id":"$id"}"""
        }

        server.enqueue(MockResponse().setBody("""{"retcode":0,"message":"OK","data":{"page":"1","size":"20","list":[$page1Items]}}"""))
        server.enqueue(MockResponse().setBody("""{"retcode":0,"message":"OK","data":{"page":"2","size":"20","list":[$page2Items]}}"""))
        // Remaining 4 banners (302, 200, 500, 100) return empty lists
        repeat(4) {
            server.enqueue(MockResponse().setBody("""{"retcode":0,"message":"OK","data":{"page":"1","size":"20","list":[]}}"""))
        }

        val gachaService = GachaService(NetworkClient.httpClient, NetworkClient.json)
        val passportService = PassportService(NetworkClient.httpClient, NetworkClient.json)
        val repo = GachaRepository(
            gachaService = gachaService,
            passportService = passportService,
            gachaDao = gachaDao,
            accountDao = accountDao,
            tokenVault = null,
            json = NetworkClient.json,
            pageDelayMs = 0L
        )

        val baseUrl = server.url("/gacha_info/api/getGachaLog").toString()
        val summary = repo.syncWithParams(
            params = GachaAuthParams(apiBaseUrl = baseUrl, authkey = "TEST_KEY"),
            targetUid = "100000001"
        )

        // IDs 2025..2001 = 25 new items inserted; 2000 skipped cleanly
        assertEquals(25, summary.addedCount)
        assertEquals(25, summary.perBannerAdded["301"])
        assertEquals(26, gachaDao.getByUid("100000001").size)

        // Verify page 1 requested end_id=0 and page 2 requested end_id=2006
        val req1 = server.takeRequest()
        assertTrue(req1.path!!.contains("gacha_type=301"))
        assertTrue(req1.path!!.contains("end_id=0"))

        val req2 = server.takeRequest()
        assertTrue(req2.path!!.contains("gacha_type=301"))
        assertTrue(req2.path!!.contains("end_id=2006"))
    }
}
