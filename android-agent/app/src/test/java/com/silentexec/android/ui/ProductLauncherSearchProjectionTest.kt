package com.silentexec.android.ui

import com.silentexec.android.exec.LocalLauncherCandidate
import com.silentexec.android.exec.LocalLauncherChoice
import com.silentexec.android.exec.LocalLauncherChooserCurrent
import com.silentexec.android.exec.LocalLauncherChooserScope
import com.silentexec.android.exec.LocalLauncherChooserSnapshot
import org.junit.Assert.*
import org.junit.Test

class ProductLauncherSearchProjectionTest {
    private fun row(label: String, pkg: String, component: String = "$pkg.Main") =
        LocalLauncherChoice(LocalLauncherCandidate(pkg, component, label,
            launcher = true, currentProfile = true, applicationEnabled = true,
            activityEnabled = true, exported = true, suspended = false, requiresPermission = false))

    private fun snapshot(vararg rows: LocalLauncherChoice): LocalLauncherChooserSnapshot {
        val owner = Any()
        val scope = LocalLauncherChooserScope(owner, "synthetic", 7L, 0L,
            true, true, true, true, true) {
            LocalLauncherChooserCurrent(owner, "synthetic", 7L, true, true, true, true, true)
        }
        // Presentation-only synthetic fixture; does not issue actual authority.
        return LocalLauncherChooserSnapshot(scope, rows.toList())
    }

    @Test fun literalFilterPreservesExactReferentsAndSnapshotOrder() {
        val a = row("Notes", "com.example.notes")
        val b = row("Notes", "com.example.other")
        val c = row("Archive", "com.example.archive")
        val source = snapshot(a, c, b)
        val result = requireNotNull(ProductLauncherSearchProjection.create(source, 1L, " nOtEs "))
        assertSame(source, result.snapshot)
        assertEquals(2, result.choices.size)
        assertSame(a, result.choices[0])
        assertSame(b, result.choices[1])
        assertFalse(result.contains(c))
        val packageMatch = requireNotNull(ProductLauncherSearchProjection.create(source, 2L, "example.other"))
        assertSame(b, packageMatch.choices.single())
        val componentMatch = requireNotNull(ProductLauncherSearchProjection.create(source, 3L, "other.main"))
        assertSame(b, componentMatch.choices.single())
    }

    @Test fun arabicAndNfcSearchRemainDisplayOnly() {
        val ar = row("مفكرة", "com.example.arabic")
        val accented = row("Cafe\u0301", "com.example.cafe")
        val source = snapshot(ar, accented)
        assertSame(ar, requireNotNull(ProductLauncherSearchProjection.create(source, 1L, "فكر")).choices.single())
        assertSame(accented, requireNotNull(ProductLauncherSearchProjection.create(source, 2L, "CAFÉ")).choices.single())
        val empty = requireNotNull(ProductLauncherSearchProjection.create(source, 3L, " "))
        assertSame(ar, empty.choices[0])
        assertSame(accented, empty.choices[1])
    }

    private fun bind(owner: Any, projection: ProductLauncherSearchProjection, position: Int,
                     row: LocalLauncherChoice): ProductLauncherSearchRowBinding =
        requireNotNull(ProductLauncherSearchRowBinding.bind(owner, projection, position, row, row.displayedLabel))

    @Test fun noMatchOrInvalidQueryCannotCreateSelection() {
        val source = snapshot(row("Notes", "com.example.notes"))
        val owner = Any()
        val noMatch = requireNotNull(ProductLauncherSearchProjection.create(source, 1L, "missing"))
        assertTrue(noMatch.queryValid)
        assertTrue(noMatch.choices.isEmpty())
        for (query in listOf("notes\n", "notes\u202E", "x".repeat(257))) {
            val invalid = requireNotNull(ProductLauncherSearchProjection.create(source, 2L, query))
            assertFalse(invalid.queryValid)
            assertTrue(invalid.choices.isEmpty())
            assertNull(ProductLauncherSearchRowBinding.bind(owner, invalid, 0, source.choices[0], "Notes"))
            assertNull(ProductLauncherSearchSelection.fromCheckedRow(owner, invalid, 0, 0, source.choices[0], null, "Notes"))
        }
        assertNull(ProductLauncherSearchProjection.create(source, -1L, "notes"))
    }

    @Test fun queryAbaAndForeignProjectionNeverReviveOldCheckedRow() {
        val a = row("Notes", "com.example.notes")
        val b = row("Other", "com.example.other")
        val source = snapshot(a, b)
        val ownerA = Any()
        val pa = requireNotNull(ProductLauncherSearchProjection.create(source, 1L, "notes"))
        val selected = requireNotNull(ProductLauncherSearchSelection.fromCheckedRow(ownerA, pa, 0, 0, a,
            bind(ownerA, pa, 0, a), "Notes"))
        assertTrue(selected.current(ownerA, pa, 0, a))
        val pb = requireNotNull(ProductLauncherSearchProjection.create(source, 2L, "other"))
        assertFalse(selected.current(Any(), pb, 0, b))
        val secondA = requireNotNull(ProductLauncherSearchProjection.create(source, 3L, "notes"))
        assertFalse(selected.current(Any(), secondA, 0, a))
        val foreign = requireNotNull(ProductLauncherSearchProjection.create(snapshot(a), 1L, "notes"))
        assertFalse(selected.current(Any(), foreign, 0, a))
        assertFalse(selected.current(Any(), pa, 0, a))
    }

    @Test fun checkedPositionAndExactChoiceNotStringOrForgedCopyAreRequired() {
        val a = row("Notes", "com.example.notes")
        val b = row("Notes", "com.example.other")
        val source = snapshot(a, b)
        val owner = Any()
        val p = requireNotNull(ProductLauncherSearchProjection.create(source, 1L, "notes"))
        val ba = bind(owner, p, 0, a)
        val bb = bind(owner, p, 1, b)
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(owner, p, 1, 0, b, bb, "Notes"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(owner, p, 0, 0, b, ba, "Notes"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(owner, p, 0, 0, "Notes", ba, "Notes"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(owner, p, 0, 0, LocalLauncherChoice(a.row), ba, "Notes"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(owner, p, 0, 0, a, null, "Notes"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(owner, p, 0, 0, a, bb, "Notes"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(owner, p, 0, 0, a, ba, "Other"))
        val chosen = requireNotNull(ProductLauncherSearchSelection.fromCheckedRow(owner, p, 1, 1, b, bb, "Notes"))
        assertTrue(chosen.current(owner, p, 1, b))
        assertFalse(chosen.current(owner, p, 0, a))
    }

    @Test fun staleNativeListAndRowBindingCannotMintNewChoiceAtSamePosition() {
        val a = row("Area", "com.example.a")
        val b = row("Other", "com.example.b")
        val source = snapshot(a, b)
        val oldList = Any()
        val newList = Any()
        val pa = requireNotNull(ProductLauncherSearchProjection.create(source, 1L, "area"))
        val pb = requireNotNull(ProductLauncherSearchProjection.create(source, 2L, "other"))
        val oldRow = bind(oldList, pa, 0, a)
        val newRow = bind(newList, pb, 0, b)
        // Old view at the same relative position cannot mint the new item,
        // even if the new adapter and native checked index now name it.
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(newList, pb, 0, 0, b, oldRow, "Area"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(newList, pb, 0, 0, b, oldRow, "Other"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(oldList, pb, 0, 0, b, newRow, "Other"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(newList, pb, 0, 0, a, oldRow, "Area"))
        // A current view can mint its visible current choice once both
        // independently bound list and exact original choice agree.
        val current = requireNotNull(ProductLauncherSearchSelection.fromCheckedRow(newList, pb, 0, 0, b, newRow, "Other"))
        assertTrue(current.current(newList, pb, 0, b))
        // A→B→A with equal text and row referent is still a new list/projection.
        val secondA = requireNotNull(ProductLauncherSearchProjection.create(source, 3L, "area"))
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(Any(), secondA, 0, 0, a, oldRow, "Area"))

        val sameA = row("Notes", "com.example.samea")
        val sameB = row("Notes", "com.example.sameb")
        val sameSource = snapshot(sameA, sameB)
        val x = requireNotNull(ProductLauncherSearchProjection.create(sameSource, 1L, "example.samea"))
        val y = requireNotNull(ProductLauncherSearchProjection.create(sameSource, 2L, "example.sameb"))
        val sameOldView = bind(oldList, x, 0, sameA)
        assertNull(ProductLauncherSearchSelection.fromCheckedRow(newList, y, 0, 0, sameB, sameOldView, "Notes"))
    }
}
