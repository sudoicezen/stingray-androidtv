package org.jellyfin.androidtv.stingray

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class StingrayUpdaterTest : FunSpec({
	test("a later version is newer") {
		StingrayUpdater.isNewer("0.5.0", "0.4.0") shouldBe true
		StingrayUpdater.isNewer("0.4.1", "0.4.0") shouldBe true
		StingrayUpdater.isNewer("1.0.0", "0.9.9") shouldBe true
		StingrayUpdater.isNewer("0.10.0", "0.9.0") shouldBe true // numbers, not text
	}

	test("the same or an older version is not") {
		StingrayUpdater.isNewer("0.4.0", "0.4.0") shouldBe false
		StingrayUpdater.isNewer("0.3.1", "0.4.0") shouldBe false
	}

	test("tags and development builds are read") {
		StingrayUpdater.isNewer("v0.5.0", "0.4.0") shouldBe true
		StingrayUpdater.isNewer("0.4.0", "0.4.0-dev.1") shouldBe false // same release line
		StingrayUpdater.isNewer("0.4", "0.3.9") shouldBe true
	}

	test("anything unreadable is never offered") {
		StingrayUpdater.isNewer(null, "0.4.0") shouldBe false
		StingrayUpdater.isNewer("latest", "0.4.0") shouldBe false
		StingrayUpdater.isNewer("0.5.0", null) shouldBe false
	}
})
