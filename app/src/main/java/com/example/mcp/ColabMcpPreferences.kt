package com.example.mcp

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.colabMcpDataStore: DataStore<Preferences> by preferencesDataStore(name = "colab_mcp_bridge_prefs")

data class ColabMcpStoredConfig(
    val bridgeFolderId: String? = null,
    val notebookFileId: String? = null,
    val tunnelUrl: String = "",
    val preferredTransport: McpTransportMode = McpTransportMode.DRIVE_RELAY,
    val lastPresetId: String = ColabRenderPreset.TURNTABLE_1080P60.presetId
)

/**
 * Stores non-sensitive Colab MCP workspace metadata (Drive folder/notebook IDs and validated
 * public HTTPS endpoint preference). OAuth access tokens and bearer tokens are NEVER written to disk.
 */
class ColabMcpPreferences(private val context: Context) {

    private val keyFolderId = stringPreferencesKey("bridge_folder_id")
    private val keyNotebookId = stringPreferencesKey("notebook_file_id")
    private val keyTunnelUrl = stringPreferencesKey("https_tunnel_url")
    private val keyTransport = stringPreferencesKey("preferred_transport")
    private val keyPreset = stringPreferencesKey("last_preset_id")

    val configFlow: Flow<ColabMcpStoredConfig> = context.colabMcpDataStore.data.map { prefs ->
        val transportRaw = prefs[keyTransport]
        val transport = McpTransportMode.entries.firstOrNull { it.name == transportRaw }
            ?: McpTransportMode.DRIVE_RELAY
        ColabMcpStoredConfig(
            bridgeFolderId = prefs[keyFolderId],
            notebookFileId = prefs[keyNotebookId],
            tunnelUrl = prefs[keyTunnelUrl].orEmpty(),
            preferredTransport = transport,
            lastPresetId = prefs[keyPreset] ?: ColabRenderPreset.TURNTABLE_1080P60.presetId
        )
    }

    suspend fun saveWorkspaceIds(folderId: String, notebookId: String) {
        context.colabMcpDataStore.edit { prefs ->
            prefs[keyFolderId] = folderId
            prefs[keyNotebookId] = notebookId
        }
    }

    suspend fun saveTunnelUrl(url: String, preferredTransport: McpTransportMode) {
        context.colabMcpDataStore.edit { prefs ->
            prefs[keyTunnelUrl] = url
            prefs[keyTransport] = preferredTransport.name
        }
    }

    suspend fun savePreferredTransport(transport: McpTransportMode) {
        context.colabMcpDataStore.edit { prefs ->
            prefs[keyTransport] = transport.name
        }
    }
}
