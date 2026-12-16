// Copyright © 2026 Mochisoft OÜ
// SPDX-License-Identifier: AGPL-3.0-only
// This file is part of Mochi, licensed under the GNU AGPL v3 with the
// Mochi Application Interface Exception - see license.txt and license-exception.md.

package org.mochios.market.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.navigation.NavController
import com.google.gson.Gson
import org.mochios.android.R as MochiR
import org.mochios.android.api.MochiError
import org.mochios.android.api.userMessage
import org.mochios.android.i18n.LocalFormat
import org.mochios.android.model.PlaceData
import org.mochios.android.ui.components.ErrorState
import org.mochios.android.ui.components.MochiAlertDialog
import org.mochios.android.ui.components.MochiButton
import org.mochios.android.ui.components.MochiDropdownMenu
import org.mochios.android.ui.components.MochiDropdownMenuItem
import org.mochios.android.ui.components.MochiIconButton
import org.mochios.android.ui.components.MochiOutlinedButton
import org.mochios.android.ui.components.MochiTextButton
import org.mochios.android.ui.components.MochiTextField
import org.mochios.android.ui.components.PlacePicker
import org.mochios.market.R
import org.mochios.market.ui.components.rememberRegionChoices
import org.mochios.market.lib.toMinorUnits
import org.mochios.market.model.Category
import org.mochios.market.model.Condition
import org.mochios.market.model.ListingType
import org.mochios.market.model.PricingModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditListingScreen(
    navController: NavController,
    viewModel: EditListingViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val photoUpload by viewModel.photoUpload.collectAsState()
    val assetUpload by viewModel.assetUpload.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val resources = LocalResources.current
    val format = LocalFormat.current

    // Surface ViewModel-emitted events onto the snackbar host and handle the
    // terminal events (deleted / published) by navigating back.
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            when (event) {
                is EditListingEvent.Notice -> snackbar.showSnackbar(resources.getString(event.message))
                is EditListingEvent.Error -> snackbar.showSnackbar(event.error.userMessage())
                is EditListingEvent.Deleted -> navController.popBackStack()
                is EditListingEvent.Published -> navController.popBackStack()
                is EditListingEvent.TitleRequired ->
                    snackbar.showSnackbar(resources.getString(R.string.market_editor_title_required))
                is EditListingEvent.TooLarge -> snackbar.showSnackbar(
                    resources.getString(
                        R.string.market_editor_asset_too_large,
                        event.name,
                        format.formatFileSize(event.maximum),
                    ),
                )
            }
        }
    }

    // While a publish is under way the form takes no edit (the view model
    // refuses one): the field being typed in lets go and the keyboard closes.
    val publishing = state.publishStatus == SaveStatus.SAVING
    val focus = LocalFocusManager.current
    LaunchedEffect(publishing) {
        if (publishing) focus.clearFocus()
    }

    var showDeleteConfirm by remember { mutableStateOf(false) }
    var assetToDelete by remember { mutableStateOf<String?>(null) }
    val regionChoices = rememberRegionChoices(state.regions)
    val (reserveProblem, instantProblem) = auctionProblems(state)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (state.isNew) stringResource(R.string.market_editor_title_new)
                        else stringResource(R.string.market_editor_title_edit),
                    )
                },
                navigationIcon = {
                    MochiIconButton(onClick = { navController.popBackStack() }) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.market_editor_back),
                        )
                    }
                },
                actions = {
                    SaveStatusBadge(state.saveStatus)
                    MochiTextButton(
                        onClick = { viewModel.save() },
                        enabled = state.loaded &&
                            state.saveStatus != SaveStatus.SAVING &&
                            !publishing &&
                            state.title.isNotBlank() &&
                            !priceBelowStripeMinimum(state),
                    ) {
                        Text(stringResource(R.string.market_editor_save))
                    }
                },
            )
        },
    ) { padding ->
        if (state.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }
        // A listing that did not load is not editable: its form would hold
        // defaults, which the first save would write over the draft.
        if (!state.loaded) {
            ErrorState(
                error = state.error ?: MochiError.Unknown(null),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                onRetry = viewModel::retry,
            )
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            // Stripe onboarding banner at top if account is not yet onboarded
            // — gated explicitly on `== false` so the banner stays hidden
            // while the status is still loading.
            if (state.stripeOnboarded == false) {
                StripeOnboardingBanner()
            }

            // ---- Basic info ----
            EditorSection(title = stringResource(R.string.market_editor_section_basic)) {
                MochiTextField(
                    value = state.title,
                    onValueChange = viewModel::setTitle,
                    label = { Text(stringResource(R.string.market_editor_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.padding(top = 8.dp))
                MochiTextField(
                    value = state.description,
                    onValueChange = viewModel::setDescription,
                    label = { Text(stringResource(R.string.market_editor_description)) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.padding(top = 8.dp))
                CategoryDropdown(
                    categories = state.categories,
                    selected = state.category,
                    onChange = viewModel::setCategory,
                )
                Spacer(Modifier.padding(top = 8.dp))
                ConditionRadioRow(
                    condition = state.condition,
                    onChange = viewModel::setCondition,
                )
                // Stock — only meaningful for non-auction listings (auctions
                // sell a single unit). Unlimited toggle maps to quantity 0.
                if (state.pricing != PricingModel.AUCTION) {
                    Spacer(Modifier.padding(top = 8.dp))
                    MochiTextField(
                        value = if (state.unlimitedStock) "" else state.quantityText,
                        onValueChange = viewModel::setQuantity,
                        label = { Text(stringResource(R.string.market_editor_stock)) },
                        placeholder = if (state.unlimitedStock) {
                            { Text(stringResource(R.string.market_editor_stock_unlimited)) }
                        } else {
                            null
                        },
                        enabled = !state.unlimitedStock,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SwitchRow(
                        label = stringResource(R.string.market_editor_stock_unlimited),
                        checked = state.unlimitedStock,
                        onChange = viewModel::setUnlimitedStock,
                    )
                }
            }

            // ---- Pricing ----
            EditorSection(title = stringResource(R.string.market_editor_section_pricing)) {
                PricingModelSelector(
                    pricing = state.pricing,
                    currency = state.currency,
                    priceText = state.priceText,
                    interval = state.interval,
                    durationDays = state.durationDays,
                    reserveText = state.reserveText,
                    instantText = state.instantText,
                    opensAt = state.opensAt,
                    minimum = minimumCharge(state),
                    reserveProblem = reserveProblem,
                    instantProblem = instantProblem,
                    onPricingChange = viewModel::setPricing,
                    onCurrencyChange = viewModel::setCurrency,
                    onPriceChange = viewModel::setPriceText,
                    onIntervalChange = viewModel::setInterval,
                    onDurationChange = viewModel::setDurationDays,
                    onReserveChange = viewModel::setReserveText,
                    onInstantChange = viewModel::setInstantText,
                    onOpensChange = viewModel::setOpensAt,
                )
            }

            // ---- Photos ----
            EditorSection(title = stringResource(R.string.market_editor_section_photos)) {
                PhotoManager(
                    photos = state.photos,
                    onUpload = { uris ->
                        viewModel.uploadPhoto(uris)
                    },
                    onDelete = viewModel::deletePhoto,
                    onReorder = viewModel::reorderPhotos,
                    upload = photoUpload,
                )
            }

            // ---- Digital assets (only for digital listings) ----
            if (state.type == ListingType.DIGITAL) {
                EditorSection(title = stringResource(R.string.market_editor_section_assets)) {
                    DigitalAssetsManager(
                        assets = state.assets,
                        onUpload = { uris ->
                            viewModel.uploadAsset(uris)
                        },
                        onDelete = { assetToDelete = it },
                        onReorder = viewModel::reorderAssets,
                        onAddExternal = viewModel::addExternalAsset,
                        upload = assetUpload,
                    )
                }
            }

            // ---- Delivery ----
            EditorSection(title = stringResource(R.string.market_editor_section_delivery)) {
                DeliveryTypeRadioRow(
                    type = state.type,
                    onChange = viewModel::setType,
                )
                Spacer(Modifier.padding(top = 8.dp))
                if (state.type == ListingType.PHYSICAL) {
                    SwitchRow(
                        label = stringResource(R.string.market_editor_pickup),
                        checked = state.pickup,
                        onChange = viewModel::setPickup,
                    )
                    SwitchRow(
                        label = stringResource(R.string.market_editor_shipping),
                        checked = state.shipping,
                        onChange = viewModel::setShipping,
                    )
                } else {
                    SwitchRow(
                        label = stringResource(R.string.market_editor_download),
                        checked = state.download,
                        onChange = viewModel::setDownload,
                    )
                }
                Spacer(Modifier.padding(top = 8.dp))
                MochiTextField(
                    value = state.information,
                    onValueChange = viewModel::setInformation,
                    label = { Text(stringResource(R.string.market_listing_detail_information_heading)) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // ---- Shipping zones (conditional) ----
            if (state.type == ListingType.PHYSICAL && state.shipping) {
                EditorSection(title = stringResource(R.string.market_editor_section_shipping_zones)) {
                    ShippingZonesEditor(
                        zones = state.zones,
                        currency = state.currency,
                        choices = regionChoices,
                        onChange = viewModel::saveZones,
                    )
                }
            }

            // ---- Location ----
            EditorSection(title = stringResource(R.string.market_editor_section_location)) {
                val parsed = remember(state.location) {
                    parseLocationToPlace(state.location)
                }
                PlacePicker(
                    place = parsed,
                    onPlaceSelected = { place ->
                        viewModel.setLocation(Gson().toJson(place))
                    },
                )
            }

            // ---- Tags ----
            EditorSection(title = stringResource(R.string.market_editor_section_tags)) {
                MochiTextField(
                    value = state.tagsText,
                    onValueChange = viewModel::setTagsText,
                    label = { Text(stringResource(R.string.market_editor_tags_field)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // ---- Fee preview, from the fee terms the editor read ----
            val fees = state.fees
            if (fees != null) {
                val priceMinor = remember(state.priceText, state.currency) {
                    toMinorUnits(state.priceText, state.currency)
                }
                EditorSection(title = stringResource(R.string.market_editor_section_fee_preview)) {
                    FeePreview(
                        price = priceMinor,
                        currency = state.currency,
                        pricing = state.pricing,
                        percent = fees.platform,
                    )
                }
            }

            // ---- Publish / Delete actions ----
            Spacer(Modifier.padding(top = 8.dp))
            MochiButton(
                onClick = { viewModel.publish() },
                enabled = state.publishStatus != SaveStatus.SAVING &&
                    state.title.isNotBlank() &&
                    !priceBelowStripeMinimum(state) &&
                    reserveProblem == null &&
                    instantProblem == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.publishStatus == SaveStatus.SAVING) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.market_editor_publishing))
                } else {
                    Text(stringResource(R.string.market_editor_publish))
                }
            }
            if (!state.isNew) {
                MochiOutlinedButton(
                    onClick = { showDeleteConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.market_editor_delete))
                }
            }
            Spacer(Modifier.padding(top = 24.dp))
        }
    }

    if (showDeleteConfirm) {
        // Stays open, its button spinning, until the delete answers: success
        // leaves the editor, a failure leaves the confirmation up.
        MochiAlertDialog(
            onDismissRequest = { if (!state.isDeleting) showDeleteConfirm = false },
            title = stringResource(R.string.market_editor_delete_confirm_title),
            text = stringResource(R.string.market_editor_delete_confirm_message),
            confirmText = stringResource(R.string.market_editor_delete),
            onConfirm = { viewModel.deleteListing() },
            confirmLoading = state.isDeleting,
            destructive = true,
            dismissText = stringResource(R.string.market_editor_zone_cancel),
            dismissEnabled = !state.isDeleting,
        )
    }

    // An asset is the file a buyer pays for and the server drops it at once,
    // so its delete asks first. The confirmation stays up until the delete
    // answers: success takes the asset off the list and the dialog with it.
    val pendingAsset = assetToDelete?.let { id -> state.assets.find { it.id == id } }
    if (pendingAsset != null) {
        MochiAlertDialog(
            onDismissRequest = { if (!state.isDeletingAsset) assetToDelete = null },
            title = stringResource(R.string.market_editor_asset_delete_confirm_title),
            confirmText = stringResource(MochiR.string.common_delete),
            onConfirm = { viewModel.deleteAsset(pendingAsset.id) },
            confirmLoading = state.isDeletingAsset,
            destructive = true,
            dismissText = stringResource(MochiR.string.common_cancel),
            dismissEnabled = !state.isDeletingAsset,
        )
    }
}

/**
 * A titled group of the editor's fields, laid straight on the page at full
 * width rather than in a card as lib's `Section` draws it.
 */
@Composable
private fun EditorSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(12.dp))
        content()
    }
}

@Composable
private fun SaveStatusBadge(status: SaveStatus) {
    when (status) {
        SaveStatus.SAVING -> {
            CircularProgressIndicator(
                modifier = Modifier
                    .padding(end = 4.dp)
                    .size(16.dp),
                strokeWidth = 2.dp,
            )
        }
        SaveStatus.SAVED -> {
            Icon(
                Icons.Default.Check,
                contentDescription = stringResource(R.string.market_editor_saved),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(end = 4.dp)
                    .size(20.dp),
            )
        }
        SaveStatus.ERROR -> {
            Icon(
                Icons.Default.Error,
                contentDescription = stringResource(R.string.market_editor_save_failed),
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .padding(end = 4.dp)
                    .size(20.dp),
            )
        }
        SaveStatus.IDLE -> Unit
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CategoryDropdown(
    categories: List<Category>,
    selected: String,
    onChange: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val active = categories.firstOrNull { it.id == selected }
    val label = active?.name ?: stringResource(R.string.market_editor_category_none)
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
    ) {
        MochiTextField(
            value = label,
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.market_editor_category)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )
        MochiDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            categories.forEach { cat ->
                MochiDropdownMenuItem(
                    text = { Text(cat.name) },
                    onClick = {
                        onChange(cat.id)
                        expanded = false
                    },
                    selected = selected == cat.id,
                )
            }
        }
    }
}

@Composable
private fun ConditionRadioRow(
    condition: Condition?,
    onChange: (Condition?) -> Unit,
) {
    Column {
        Text(
            text = stringResource(R.string.market_editor_condition),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioRowItem(
                selected = condition == Condition.NEW,
                onSelect = { onChange(Condition.NEW) },
                label = stringResource(R.string.market_editor_condition_new),
            )
            RadioRowItem(
                selected = condition == Condition.USED,
                onSelect = { onChange(Condition.USED) },
                label = stringResource(R.string.market_editor_condition_used),
            )
            RadioRowItem(
                selected = condition == Condition.REFURBISHED,
                onSelect = { onChange(Condition.REFURBISHED) },
                label = stringResource(R.string.market_editor_condition_refurbished),
            )
        }
    }
}

@Composable
private fun DeliveryTypeRadioRow(
    type: ListingType,
    onChange: (ListingType) -> Unit,
) {
    Column {
        Text(
            text = stringResource(R.string.market_editor_type),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioRowItem(
                selected = type == ListingType.PHYSICAL,
                onSelect = { onChange(ListingType.PHYSICAL) },
                label = stringResource(R.string.market_editor_type_physical),
            )
            RadioRowItem(
                selected = type == ListingType.DIGITAL,
                onSelect = { onChange(ListingType.DIGITAL) },
                label = stringResource(R.string.market_editor_type_digital),
            )
        }
    }
}

@Composable
private fun RadioRowItem(
    selected: Boolean,
    onSelect: () -> Unit,
    label: String,
) {
    Row(
        modifier = Modifier
            .selectable(selected = selected, onClick = onSelect)
            .padding(start = 0.dp, top = 4.dp, end = 16.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/**
 * Local placeholder; the shared
 * [org.mochios.market.ui.components.StripeOnboardingBanner] needs a repository
 * and return URL this screen does not wire.
 */
@Composable
private fun StripeOnboardingBanner() {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.market_editor_stripe_banner_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Text(
                text = stringResource(R.string.market_editor_stripe_banner_description),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

private fun parseLocationToPlace(json: String): PlaceData? {
    if (json.isBlank()) return null
    return runCatching {
        Gson().fromJson(json, PlaceData::class.java)
    }.getOrNull() ?: PlaceData(name = json.trim())
}
