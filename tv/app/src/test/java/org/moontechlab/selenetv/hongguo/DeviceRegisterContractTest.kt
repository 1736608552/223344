package org.moontechlab.selenetv.hongguo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceRegisterContractTest {

    @Test
    fun registerHosts_includesPrimaryAndFqnovelFallbacks() {
        assertEquals(
            listOf(
                "https://log.snssdk.com",
                "https://log5-applog-lq.fqnovel.com",
                "https://log5-applog-lf.fqnovel.com",
            ),
            DeviceRegister.REGISTER_HOSTS,
        )
    }

    @Test
    fun urls_coverAllRegisterHostsInOrder() {
        val urls = DeviceRegister.urls()
        assertEquals(DeviceRegister.REGISTER_HOSTS.size, urls.size)
        DeviceRegister.REGISTER_HOSTS.forEachIndexed { idx, host ->
            assertTrue(urls[idx].startsWith("$host/service/2/device_register/"))
        }
    }
}
