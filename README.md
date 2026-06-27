# Green Log Reorder

A RuneLite plugin that reorders the in-game **Collection Log** so the things you still need float
to the top — while keeping every record visible (nothing is hidden or removed).

## Features

- **Reorder items** — on each collection log page, un-obtained (pending) items are kept at the top
  and obtained items are moved to the bottom of the grid.
- **Reorder categories** — in each tab's left-side list (Bosses / Raids / Clues / Minigames /
  Other), pages that still have pending items are kept at the top and fully-completed ("green")
  pages drop to the bottom.

Both behaviours re-apply automatically every time the log is opened or a page/tab is switched.
Completed/obtained entries are never hidden — they're just sorted to the bottom.

## Configuration

| Setting | Default | Description |
|---------|---------|-------------|
| Reorder items | on | Pending items first, obtained items at the bottom of each page. |
| Reorder categories | on | Pending pages first, completed (green) pages at the bottom of each tab. |

Turning a setting off (or disabling the plugin) restores the game's natural order.

## How it works

The game already encodes completion in the widgets: obtained items render fully opaque
(`opacity == 0`) while un-obtained ones are faded, and a fully-completed category name is drawn in
the game's "completed" green. The plugin reads that visual state directly on each collection-log
draw and re-packs the entries into their existing grid/list cells in the new order — so no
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
