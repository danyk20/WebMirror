package app.webmirror.android

import app.webmirror.android.input.AccessibilityToggle.withService
import app.webmirror.android.input.AccessibilityToggle.withoutService
import org.junit.Test
import org.junit.Assert.assertEquals

class AccessibilityToggleTest {
    private val me = "app.webmirror.android/app.webmirror.android.input.RemoteInputService"
    private val short = "app.webmirror.android/.input.RemoteInputService"
    private val other = "com.other/com.other.Svc"
    private val third = "com.third/.Third"

    @Test fun addsToNullEmptyAndNullText() {
        assertEquals(me, withService(null, me))
        assertEquals(me, withService("", me))
        assertEquals(me, withService("null", me))
    }

    @Test fun addsOnceAndKeepsOrder() {
        assertEquals("$other:$third:$me", withService("$other:$third", me))
        assertEquals("$other:$me", withService("$other:$me", me))
        assertEquals("$other:$short", withService("$other:$short", me))
    }

    @Test fun removesOnlyOurs() {
        assertEquals("$other:$third", withoutService("$other:$me:$third", me))
        assertEquals(other, withoutService("$other:$short", me))
        assertEquals("", withoutService(me, me))
    }

    @Test fun removeHandlesMissingAndEmpty() {
        assertEquals("$other:$third", withoutService("$other:$third", me))
        assertEquals("", withoutService(null, me))
        assertEquals("", withoutService("null", me))
    }
}
