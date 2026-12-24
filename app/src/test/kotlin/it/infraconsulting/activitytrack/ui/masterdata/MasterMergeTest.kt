/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.ui.masterdata

import it.infraconsulting.activitytrack.data.db.CompanyEntity
import it.infraconsulting.activitytrack.data.db.CompanySiteEntity
import it.infraconsulting.activitytrack.data.db.ContactEntity
import it.infraconsulting.activitytrack.data.db.MaterialEntity
import it.infraconsulting.activitytrack.data.db.WorkScheduleEntity
import kotlin.test.Test
import kotlin.test.assertEquals

/* a dialog of the master data keeps what a sync stored while it was open (issue #199) */
class MasterMergeTest {
	@Test
	fun onlyTheChangedFieldsAreSaved() {
		val c = CompanyEntity(id = 1, name = "Acme", color = 1, connectorId = "x", connectorConfig = """{"url":"a","days":3}""")
		val now = c.copy(color = 2, archived = true, connectorConfig = """{"url":"a","days":5}""")
		assertEquals(now.copy(name = "Acme Ltd"), merged(c, c.copy(name = "Acme Ltd"), now))
		assertEquals("""{"url":"b","days":5}""", merged(c, c.copy(connectorConfig = """{"url":"b","days":3}"""), now).connectorConfig)
		/* another connector starts without the options of the old one */
		assertEquals("y" to null, merged(c, c.copy(connectorId = "y", connectorConfig = null), now).let { it.connectorId to it.connectorConfig })
		/* the connector changed meanwhile: the options typed were the old one's */
		assertEquals(null, merged(c, c.copy(connectorConfig = """{"url":"b"}"""), c.copy(connectorId = "z", connectorConfig = null)).connectorConfig)

		val m = MaterialEntity(id = 1, name = "Cable", unit = null, unitCostCents = 100)
		/* an empty field of the form is the missing value */
		assertEquals(m.copy(name = "Cable 2", unit = "m"), merged(m, m.copy(name = "Cable 2", unit = ""), m.copy(unit = "m")))
	}

	@Test
	fun aPointAndAnIntervalGoWhole() {
		val s = CompanySiteEntity(id = 1, companyId = 1, label = "HQ", lat = 45.0, lon = 9.0)
		val now = s.copy(lat = 46.0, lon = 10.0, address = "Via Roma")
		assertEquals(now.copy(label = "Main"), merged(s, s.copy(label = "Main", address = ""), now))
		assertEquals(now.copy(lat = 45.0, lon = 9.0, radiusM = 50), merged(s, s.copy(radiusM = 50), now))
		val w = WorkScheduleEntity(id = 1, dayOfWeek = 1, startMin = 480, endMin = 720)
		assertEquals(w.copy(startMin = 500), merged(w, w.copy(startMin = 500), w.copy(endMin = 700)))
	}

	@Test
	fun contactNumbersOneByOne() {
		val c = ContactEntity(id = 1, clientId = 1, name = "Ann")
		assertEquals(c.copy(name = "Anna", email = "a@example.org"), merged(c, c.copy(name = "Anna", email = ""), c.copy(email = "a@example.org")))
		assertEquals(listOf("2", "3", "4"), mergedNumbers(listOf("1", "2"), listOf("2", " 4 ", ""), listOf("1", "2", "3")))
		assertEquals(listOf("1", "3"), mergedNumbers(listOf("1", "2"), listOf("1", "2"), listOf("1", "3")))
	}
}
