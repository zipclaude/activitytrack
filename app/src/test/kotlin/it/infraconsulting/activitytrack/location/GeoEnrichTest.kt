/* SPDX-License-Identifier: GPL-3.0-or-later */
/* SPDX-FileCopyrightText: 2026 Flavio Visentin <flavio-activitytrack@infraconsulting.it> */
package it.infraconsulting.activitytrack.location

import it.infraconsulting.activitytrack.data.geo.GeoHttpException
import java.io.IOException
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GeoEnrichTest {
	/* finding B18: OSRM tells "no route" with HTTP 400, repeated for ever and holding back every other travel */
	@Test
	fun noRouteIsAnAnswer() {
		assertTrue(GeoEnrichWorker.refused(GeoHttpException(400, "router.example")))
		for (code in listOf(401, 403, 408, 429, 500, 502, 503))
			assertFalse(GeoEnrichWorker.refused(GeoHttpException(code, "router.example")), "$code")
		assertFalse(GeoEnrichWorker.refused(UnknownHostException("router.example")))
		assertFalse(GeoEnrichWorker.refused(IOException()))
	}
}
