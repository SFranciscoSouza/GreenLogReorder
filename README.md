# Green Log Reorder

A RuneLite plugin that reorders the in-game **Collection Log** and **Combat Achievements** boss list
so the things you still need float to the top — while keeping every record visible (nothing is
hidden or removed).

## Features

- **Reorder items** — on each collection log page, un-obtained (pending) items are kept at the top
  and obtained items are moved to the bottom of the grid.
- **Reorder categories** — in each tab's left-side list (Bosses / Raids / Clues / Minigames /
  Other), pages that still have pending items are kept at the top and fully-completed ("green")
  pages drop to the bottom.
- **Reorder combat achievement bosses** — in the Combat Achievements boss list, bosses that still
  have tasks left are kept at the top and fully-completed ("green") bosses drop to the bottom.

All three re-apply automatically every time the interface is opened, a page/tab is switched, or the
boss list is searched. Completed/obtained entries are never hidden — they're just sorted to the
bottom, and within each group the game's own order is preserved.

## Configuration

A single **Lists to reorder** multi-select, with all three entries selected by default. Ctrl-click
to toggle one:

| Entry | Effect when selected |
|-------|----------------------|
| Collection log items | Pending items first, obtained items at the bottom of each page. |
| Collection log categories | Pending pages first, completed (green) pages at the bottom of each tab. |
| Combat achievement bosses | Bosses with tasks left first, completed (green) bosses at the bottom. |

Deselecting an entry (or disabling the plugin) restores the game's natural order for that list.

If you're upgrading from a version with three separate on/off toggles, your settings carry over
automatically the first time the plugin starts.

## How it works

The game already encodes completion in the widgets: obtained items render fully opaque
(`opacity == 0`) while un-obtained ones are faded, and a fully-completed category or boss name is
drawn in the game's "completed" green. The plugin reads that visual state directly on each draw and
re-packs the entries into the grid/list cells they already occupy in the new order — so no
collection-log syncing or account data is required, and the layout's size never changes.

## Networking

This plugin makes no network requests and stores no data.

## Build

```bash
./gradlew build   # compile
./gradlew run     # launch a developer-mode RuneLite client with the plugin loaded
```

## License

BSD 2-Clause. See [LICENSE](LICENSE).
