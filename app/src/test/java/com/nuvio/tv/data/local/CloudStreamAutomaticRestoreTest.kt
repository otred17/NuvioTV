package com.nuvio.tv.data.local
import com.nuvio.tv.domain.model.PluginRepository
import com.nuvio.tv.domain.model.RepositoryType
import com.nuvio.tv.domain.model.ScraperInfo
import org.junit.Assert.*
import org.junit.Test
class CloudStreamAutomaticRestoreTest {
    private fun row(id:String,repo:String,type:RepositoryType,manifest:Boolean=true)=ScraperInfo(
        id,id,"","1","file",listOf("tv"),false,manifest,null,emptyList(),repo,null,type)
    @Test fun restoresOnlyEligibleDexWithoutChangingJsOrDisabledRepositories() {
        val repos=listOf(PluginRepository("on","on","https://example.invalid",enabled=true),
            PluginRepository("off","off","https://example.invalid",enabled=false))
        val rows=listOf(row("dex","on",RepositoryType.EXTERNAL_DEX),row("js","on",RepositoryType.NUVIO_JS),
            row("off","off",RepositoryType.EXTERNAL_DEX),row("manifest","on",RepositoryType.EXTERNAL_DEX,false),
            row("orphan","none",RepositoryType.EXTERNAL_DEX))
        val restored=restoreAutomaticCloudStreamRows(rows,repos)
        assertTrue(restored[0].enabled)
        assertEquals(rows.drop(1),restored.drop(1))
        assertEquals(restored,restoreAutomaticCloudStreamRows(restored,repos))
    }
}