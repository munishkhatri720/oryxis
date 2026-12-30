package dev.oryxisandroid

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import uniffi.oryxis_mobile.StorageAccount
import uniffi.oryxis_mobile.StorageDraft
import uniffi.oryxis_mobile.StorageProvider
import uniffi.oryxis_mobile.storageProvider

private val StorageProvider.title
    get() = when (this) {
        StorageProvider.AWS -> R.string.provider_aws
        StorageProvider.CLOUDFLARE_R2 -> R.string.provider_r2
        StorageProvider.BACKBLAZE_B2 -> R.string.provider_b2
        StorageProvider.WASABI -> R.string.provider_wasabi
        StorageProvider.DIGITAL_OCEAN -> R.string.provider_do
        StorageProvider.OTHER -> R.string.provider_other
    }

/** The storage accounts. */
@Composable
fun Storages(ui: UiState, model: AppModel) =
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.small, bottom = Space.button)) {
        if (ui.library.storages.isEmpty()) {
            item {
                val add = stringResource(R.string.new_storage)
                EmptyState(R.string.no_storages, R.string.no_storages_text, add, { model.show(Page.EditStorage(null)) }) {
                    Picture(R.drawable.ic_bucket)
                }
            }
        }
        rows(ui.library.storages, { it.id }) { account, shape ->
            ItemRow(
                account.name,
                shape,
                icon = { IconTile(R.drawable.ic_bucket) },
                onClick = { if (account.hasKeys) model.open(account) else model.show(Page.EditStorage(account)) },
                trailing = {
                    IconButton({ model.show(Page.EditStorage(account)) }) {
                        Glyph(R.drawable.ic_edit, stringResource(R.string.edit_of, account.name), 22.dp)
                    }
                },
            ) {
                val place = account.bucket ?: account.region.ifEmpty { account.endpoint.substringAfter("://") }
                Text(listOf(stringResource(account.provider.title), place).filter { it.isNotEmpty() }.joinToString(" · "))
                if (!account.hasKeys) Text(stringResource(R.string.storage_without_keys), color = MaterialTheme.colorScheme.tertiary)
                if (account.endpoint.startsWith("http://")) {
                    Text(stringResource(R.string.unencrypted_title), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

@Composable
fun EditStorage(account: StorageAccount?, ui: UiState, model: AppModel, onBack: () -> Unit) {
    var name by remember { mutableStateOf(account?.name.orEmpty()) }
    var provider by remember { mutableStateOf(account?.provider ?: StorageProvider.AWS) }
    var region by remember { mutableStateOf(account?.region.orEmpty()) }
    var endpoint by remember { mutableStateOf(account?.endpoint.orEmpty()) }
    var accessKey by remember { mutableStateOf("") }
    var secretKey by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var keepToken by remember { mutableStateOf(account?.hasSessionToken == true) }
    var bucket by remember { mutableStateOf(account?.bucket.orEmpty()) }
    val preset = remember(provider) { storageProvider(provider) }
    var pathStyle by remember { mutableStateOf(account?.pathStyle ?: storageProvider(provider).pathStyle) }
    var unencrypted by remember { mutableStateOf(account?.unencrypted == true) }
    val open = preset.needsEndpoint && endpoint.trim().startsWith("http://", ignoreCase = true)
    val stored = account?.hasKeys == true
    val draft = StorageDraft(
        account?.id, name, provider, region, endpoint, pathStyle, open && unencrypted, bucket.trim().ifEmpty { null },
        accessKey.trim().ifEmpty { null }, secretKey.trim().ifEmpty { null }, if (keepToken) null else token.trim(),
    )
    val ready = name.isNotBlank() && (!preset.needsRegion || region.isNotBlank()) && (!preset.needsEndpoint || endpoint.isNotBlank()) &&
        (stored || accessKey.isNotBlank() && secretKey.isNotBlank()) && (!open || unencrypted)
    // What was tried and failed can be kept all the same: the phone may only
    // be offline.
    var tried by remember { mutableStateOf<StorageDraft?>(null) }

    Form(
        if (account == null) R.string.new_storage else R.string.edit_storage,
        ui, onBack, stringResource(R.string.storage_test_and_save), ready,
        onDone = {
            tried = draft
            model.save(draft, test = true)
        },
    ) {
        if (ui.error != null && tried == draft && ready) {
            // The form may be scrolled to its end by now.
            val sight = remember { BringIntoViewRequester() }
            LaunchedEffect(Unit) { sight.bringIntoView() }
            Box(Modifier.bringIntoViewRequester(sight)) {
                SideButton(R.string.storage_save_untested, R.drawable.ic_check, !ui.busy) { model.save(draft, test = false) }
            }
        }
        FormSection {
            Field(stringResource(R.string.name), name) { name = it }
            Choice(
                stringResource(R.string.storage_provider), provider, StorageProvider.entries, names(),
            ) {
                if (it != null && it != provider) {
                    provider = it
                    pathStyle = storageProvider(it).pathStyle
                }
            }
            if (preset.needsEndpoint) {
                val r2 = provider == StorageProvider.CLOUDFLARE_R2
                Field(
                    stringResource(if (r2) R.string.storage_r2_address else R.string.address), endpoint, keyboard = KeyboardType.Uri,
                    help = stringResource(if (r2) R.string.storage_r2_address_text else R.string.storage_address_text),
                ) { endpoint = it }
                if (open) {
                    Note(stringResource(R.string.storage_unencrypted), isError = true)
                    Setting(stringResource(R.string.storage_allow_unencrypted), unencrypted) { unencrypted = it }
                }
            } else {
                Field(
                    stringResource(R.string.storage_region), region, keyboard = KeyboardType.Uri,
                    help = stringResource(
                        if (provider == StorageProvider.BACKBLAZE_B2) R.string.storage_region_b2 else R.string.storage_region_text,
                        preset.exampleRegion,
                    ),
                ) { region = it }
            }
        }
        FormSection(R.string.storage_keys) {
            Hint(stringResource(R.string.storage_keys_text))
            val kept = if (stored) stringResource(R.string.storage_kept) else null
            Field(stringResource(R.string.storage_access_key), accessKey, keyboard = KeyboardType.Password, help = kept) { accessKey = it }
            Field(stringResource(R.string.storage_secret_key), secretKey, secret = true, help = kept) { secretKey = it }
        }
        Advanced(open = account?.bucket != null) {
            Field(
                stringResource(R.string.storage_only_bucket), bucket, keyboard = KeyboardType.Uri,
                help = stringResource(R.string.storage_only_bucket_text),
            ) { bucket = it }
            if (preset.needsEndpoint) {
                Field(
                    stringResource(R.string.storage_region_optional), region, keyboard = KeyboardType.Uri,
                    help = stringResource(R.string.storage_region_optional_text),
                ) { region = it }
            }
            if (keepToken) {
                SideButton(R.string.storage_forget_token, R.drawable.ic_close) { keepToken = false }
            } else {
                Field(
                    stringResource(R.string.storage_token), token, secret = true, help = stringResource(R.string.storage_token_text),
                ) { token = it }
            }
            Setting(stringResource(R.string.storage_path_style), pathStyle) { pathStyle = it }
            Hint(stringResource(R.string.storage_path_style_text))
        }
        Hint(
            stringResource(
                if (ui.copies?.settings?.run { enabled && !secrets } == true) R.string.storage_synced_without_keys
                else R.string.storage_backed_up,
            ),
        )
        if (account != null) DeleteButton(account.name, !ui.busy) { model.delete(account) }
    }
}

@Composable
private fun names(): (StorageProvider) -> String {
    val names = StorageProvider.entries.associateWith { stringResource(it.title) }
    return { names.getValue(it) }
}
