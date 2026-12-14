package io.github.stremioauto.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.SectionedItemList
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import io.github.stremioauto.AppGraph
import io.github.stremioauto.R
import io.github.stremioauto.data.SubtitleSize
import io.github.stremioauto.data.VideoAspect
import io.github.stremioauto.player.CarPlayer

class CarSearchScreen(
    ctx: CarContext,
    private val onSubmit: (String) -> Unit,
) : Screen(ctx) {
    private var currentText: String = ""

    override fun onGetTemplate(): Template {
        val settings = AppGraph.get(carContext).settings
        val allHistory = settings.searchHistory()
        val matching = if (currentText.isBlank()) {
            allHistory
        } else {
            allHistory.filter { it.contains(currentText, ignoreCase = true) }
        }.take(6)

        val builder = SearchTemplate.Builder(
            object : SearchTemplate.SearchCallback {
                override fun onSearchTextChanged(searchText: String) {
                    val trimmed = searchText.trim()
                    if (trimmed != currentText) {
                        currentText = trimmed
                        invalidate()
                    }
                }

                override fun onSearchSubmitted(searchText: String) {
                    val q = searchText.trim()
                    if (q.isNotEmpty()) {
                        screenManager.pop()
                        onSubmit(q)
                    }
                }
            },
        )
            .setHeaderAction(Action.BACK)
            .setSearchHint(carContext.getString(R.string.search_hint))
            .setShowKeyboardByDefault(true)

        if (matching.isNotEmpty()) {
            val list = ItemList.Builder().setNoItemsMessage("No recent searches")
            matching.forEach { q ->
                list.addItem(
                    Row.Builder()
                        .setTitle(q)
                        .addText("Recent search")
                        .setOnClickListener {
                            screenManager.pop()
                            onSubmit(q)
                        }
                        .build(),
                )
            }
            builder.setItemList(list.build())
        }
        if (allHistory.isNotEmpty()) {
            builder.setActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setTitle("Clear")
                            .setOnClickListener {
                                settings.clearSearchHistory()
                                invalidate()
                            }
                            .build(),
                    )
                    .build(),
            )
        }
        return builder.build()
    }
}

class CarSettingsScreen(
    ctx: CarContext,
    private val onChanged: () -> Unit,
) : Screen(ctx) {
    private val settings = AppGraph.get(ctx).settings

    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()

        list.addItem(
            Row.Builder()
                .setTitle(carContext.getString(R.string.aspect_label))
                .addText(settings.aspect.label)
                .setBrowsable(true)
                .setOnClickListener {
                    screenManager.push(
                        CarChoiceScreen(
                            ctx = carContext,
                            title = carContext.getString(R.string.aspect_label),
                            options = VideoAspect.entries.map { it.label },
                            selectedIndex = VideoAspect.entries.indexOf(settings.aspect).coerceAtLeast(0),
                        ) { idx ->
                            settings.aspect = VideoAspect.entries[idx]
                            invalidate()
                            onChanged()
                        },
                    )
                }
                .build(),
        )

        list.addItem(
            Row.Builder()
                .setTitle(carContext.getString(R.string.subtitle_size_label))
                .addText(settings.subtitleSize.label)
                .setBrowsable(true)
                .setOnClickListener {
                    screenManager.push(
                        CarChoiceScreen(
                            ctx = carContext,
                            title = carContext.getString(R.string.subtitle_size_label),
                            options = SubtitleSize.entries.map { it.label },
                            selectedIndex = SubtitleSize.entries.indexOf(settings.subtitleSize).coerceAtLeast(0),
                        ) { idx ->
                            settings.subtitleSize = SubtitleSize.entries[idx]
                            invalidate()
                            onChanged()
                        },
                    )
                }
                .build(),
        )

        list.addItem(
            Row.Builder()
                .setTitle(carContext.getString(R.string.autoplay_next_label))
                .setToggle(
                    Toggle.Builder { on ->
                        settings.autoplayNext = on
                        onChanged()
                    }.setChecked(settings.autoplayNext).build(),
                )
                .build(),
        )

        list.addItem(
            Row.Builder()
                .setTitle(carContext.getString(R.string.keep_background_label))
                .setToggle(
                    Toggle.Builder { on ->
                        settings.keepPlayingInBackground = on
                        onChanged()
                    }.setChecked(settings.keepPlayingInBackground).build(),
                )
                .build(),
        )

        list.addItem(
            Row.Builder()
                .setTitle("Audio-only drive mode")
                .setToggle(
                    Toggle.Builder { on ->
                        settings.audioOnlyDriveModeInCar = on
                        onChanged()
                    }.setChecked(settings.audioOnlyDriveModeInCar).build(),
                )
                .build(),
        )

        list.addItem(
            Row.Builder()
                .setTitle("Auto-skip intro")
                .setToggle(
                    Toggle.Builder { on ->
                        settings.autoSkipIntro = on
                        onChanged()
                    }.setChecked(settings.autoSkipIntro).build(),
                )
                .build(),
        )

        return ListTemplate.Builder()
            .setTitle(carContext.getString(R.string.settings))
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}

private class CarChoiceScreen(
    ctx: CarContext,
    private val title: String,
    private val options: List<String>,
    private val selectedIndex: Int,
    private val onPicked: (Int) -> Unit,
) : Screen(ctx) {
    override fun onGetTemplate(): Template {
        val list = ItemList.Builder()
        options.forEach { label ->
            list.addItem(Row.Builder().setTitle(label).build())
        }
        list.setSelectedIndex(selectedIndex)
        list.setOnSelectedListener { idx ->
            onPicked(idx)
            screenManager.pop()
        }
        return ListTemplate.Builder()
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}

class CarTracksScreen(
    ctx: CarContext,
    private val player: CarPlayer,
) : Screen(ctx) {
    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder()
            .setTitle(carContext.getString(R.string.tracks))
            .setHeaderAction(Action.BACK)

        val audioTracks = player.audioTracks()
        if (audioTracks.isNotEmpty()) {
            val audioList = ItemList.Builder()
            audioTracks.forEach { t ->
                audioList.addItem(
                    Row.Builder()
                        .setTitle(if (t.isSelected) "✓ ${t.label}" else t.label)
                        .setOnClickListener {
                            player.selectAudioTrack(t)
                            invalidate()
                            screenManager.pop()
                        }
                        .build(),
                )
            }
            builder.addSectionedList(
                SectionedItemList.create(audioList.build(), carContext.getString(R.string.audio_tracks)),
            )
        }

        val subTracks = player.subtitleTracks()
        val subList = ItemList.Builder()
        subTracks.forEach { t ->
            subList.addItem(
                Row.Builder()
                    .setTitle(if (t.isSelected) "✓ ${t.label}" else t.label)
                    .setOnClickListener {
                        player.selectSubtitleTrack(t)
                        invalidate()
                        screenManager.pop()
                    }
                    .build(),
            )
        }
        builder.addSectionedList(
            SectionedItemList.create(subList.build(), carContext.getString(R.string.subtitle_tracks)),
        )

        return builder.build()
    }
}
