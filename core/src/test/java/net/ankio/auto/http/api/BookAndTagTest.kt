package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.constant.*
import org.ezbook.server.db.model.*
import org.junit.Assert.*
import org.junit.Test

class BookAndTagTest : CoreTestBase() {
    @Test fun generatedIdFallbackAndDeletion() = runBlocking<Unit> {
        BookNameAPI.add(BookNameModel().apply { name = "旅行"; remoteId = "travel"; id = 99 })
        val book = BookNameAPI.list().single()
        assertTrue(book.id > 0 && book.id != 99L)
        assertEquals("旅行", book.name)
        BookNameAPI.update(book.apply { name = "出差"; icon = "x" })
        assertEquals("出差", BookNameAPI.getBook("出差").name)
        assertEquals("出差", BookNameAPI.getBook("nope").name)
        assertEquals("出差", BookNameAPI.getDefaultBook().name)
        BookNameAPI.delete(book.id)
        assertEquals("默认账本", BookNameAPI.list().single().name)
    }

    @Test fun createAndRenameNeverReplaceAnExistingBookOrReviveADeletedOne() = runBlocking<Unit> {
        fun draft(title: String) = BookNameModel().apply { name = title; remoteId = title; icon = "image-$title" }
        BookNameAPI.add(draft("家庭"))
        BookNameAPI.add(draft("旅行"))
        val first = BookNameAPI.getBook("家庭")
        val second = BookNameAPI.getBook("旅行")
        SettingAPI.set(Setting.DEFAULT_BOOK_NAME, "旅行")
        assertTrue(runCatching { BookNameAPI.add(draft(" 家庭 ")) }.exceptionOrNull() is BookNameAPI.DuplicateName)
        second.name = "家庭"
        assertTrue(runCatching { BookNameAPI.update(second) }.exceptionOrNull() is BookNameAPI.DuplicateName)
        assertEquals("image-家庭", db.bookNameDao().getById(first.id)?.icon)
        assertEquals("旅行", BookNameAPI.getDefaultBook().name)
        second.name = "出行"
        BookNameAPI.update(second)
        assertEquals(second.id, BookNameAPI.getDefaultBook().id)
        assertEquals("出行", SettingAPI.get(Setting.DEFAULT_BOOK_NAME, ""))
        BookNameAPI.delete(second.id)
        assertTrue(runCatching { BookNameAPI.update(second) }.isFailure)
        assertEquals(first.id, BookNameAPI.list().single().id)
    }

    @Test fun replaceAllAndStoreHash() = runBlocking<Unit> {
        fun book(n: String) = BookNameModel().apply { name = n; remoteId = n.lowercase() }
        BookNameAPI.put(arrayListOf(book("A"), book("B")), "abc")
        assertEquals(listOf("A", "B"), BookNameAPI.list().map { it.name }.sorted())
        assertEquals("abc", SettingAPI.get(Setting.HASH_BOOK, ""))
        BookNameAPI.put(arrayListOf(book("C")), "def")
        assertEquals("C", BookNameAPI.list().single().name)
    }

    @Test fun tagNameUniqueness() = runBlocking<Unit> {
        val tag = TagModel().apply { name = "出差"; group = "g" }
        val id = (TagAPI.put(tag) as TagAPI.SaveResult.Saved).id
        assertEquals(TagAPI.SaveResult.NameTaken, TagAPI.put(tag))
        assertFalse(TagAPI.checkNameAvailable("出差"))
        assertTrue(TagAPI.checkNameAvailable("出差", id))
        assertEquals(TagAPI.SaveResult.Saved(id), TagAPI.put(TagModel().apply { this.id = id; name = "报销" }))
        assertEquals("报销", TagAPI.getById(id)!!.name)
        assertEquals(1, TagAPI.count())
        TagAPI.remove(id)
        assertEquals(TagAPI.SaveResult.Failed, TagAPI.put(TagModel().apply { this.id = id; name = "已删除" }))
        assertEquals(0, TagAPI.count())
    }

    @Test fun batchPagingAndSearch() = runBlocking<Unit> {
        assertNull(TagAPI.batchInsert(emptyList()))
        val tags = (1..15).map { TagModel().apply { id = it.toLong(); name = "标签$it" } }
        val inserted = requireNotNull(TagAPI.batchInsert(tags, "x"))
        assertEquals(15, inserted.size)
        assertEquals(TagAPI.all().map { it.id }.toSet(), inserted.toSet())
        assertEquals(emptyList<Long>(), TagAPI.batchInsert(tags))
        assertEquals("x", SettingAPI.get(Setting.HASH_TAG, ""))
        assertEquals(15, TagAPI.list(1, 0).size)
        assertEquals(10, TagAPI.list(1, 10).size)
        assertEquals(5, TagAPI.list(2, 10).size)
        assertEquals(7, TagAPI.list(1, 20, "1").size)
    }
}
