package com.greenlogreorder;

import com.google.inject.Provides;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;

/**
 * Reorders the in-game Collection Log so the things you still need float to the top, while every
 * record stays visible (nothing is hidden):
 * <ul>
 *   <li><b>Items</b> — on each page, un-obtained (faded) items are kept first and obtained items
 *       are moved to the bottom of the grid.</li>
 *   <li><b>Categories</b> — in each tab's left-side list, pages with pending items are kept first
 *       and fully-completed ("green") pages are moved to the bottom.</li>
 * </ul>
 *
 * <p>The game itself already encodes completion in the widgets — obtained items render at full
 * opacity ({@code opacity == 0}) while un-obtained ones are faded, and a fully-completed category
 * name is drawn in the game's "completed" green ({@link #COMPLETED_PAGE_COLOR}). We read that
 * visual state directly, so no collection-log syncing is needed.
 *
 * <p>The collection log re-runs its draw script (2731) on every open / page switch / tab switch,
 * rebuilding and repositioning all children. We therefore re-apply the reorder on every fire of
 * that script. All widget work runs on the client thread.
 *
 * <p><b>Reorder without measuring the grid:</b> each pass collects the cells the entries currently
 * occupy (their {@code originalX/originalY}), sorts those cells row-major, then drops the entries
 * back into them in the desired order. Because we only ever permute entries among their own cells,
 * the layout's bounding box is unchanged and we never need to know cell size or per-row counts.
 * Restoring is the same operation with the entries left in the widget's natural (creation-order)
 * sequence — {@code getDynamicChildren()} preserves creation order regardless of position.
 */
@Slf4j
@PluginDescriptor(
	name = "Green Log Reorder",
	description = "Reorders the collection log so un-obtained items and uncompleted pages come first; completed (green) ones drop to the bottom",
	tags = {"collection", "log", "clog", "reorder", "sort", "pending", "obtained"}
)
public class GreenLogReorderPlugin extends Plugin
{
	// The cs2 script that draws/redraws a collection log page and its category list. Fires on the
	// first open and on every page/tab switch (net.runelite.api.ScriptID.COLLECTION_DRAW_LIST).
	private static final int COLLECTION_LOG_DRAW_LIST_SCRIPT = 2731;

	// Collection log interface (group 621) and the child components we touch.
	private static final int COLLECTION_LOG_GROUP = 621;   // InterfaceID.COLLECTION
	private static final int ITEMS_CONTAINER_CHILD = 37;   // ComponentID.COLLECTION_LOG_ENTRY_ITEMS (621:37)

	// One left-side category list per tab (Bosses/Raids/Clues/Minigames/Other); only the active
	// tab's list is visible, the rest are hidden. Reordering a hidden one is harmless.
	private static final int[] CATEGORY_LIST_CHILDREN = {12, 16, 32, 34, 35};

	// The game's "page fully completed" green used on category names (0x0DC10D).
	private static final int COMPLETED_PAGE_COLOR = 901389;

	@Inject
	private Client client;

	@Inject
	private ClientThread clientThread;

	@Inject
	private GreenLogReorderConfig config;

	@Provides
	GreenLogReorderConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(GreenLogReorderConfig.class);
	}

	@Override
	protected void startUp()
	{
		// If the log is already open, fix the current view on the next client cycle.
		clientThread.invokeLater(() ->
		{
			applyReorder();
			return true;
		});
	}

	@Override
	protected void shutDown()
	{
		// Put the currently-open page back the way the game drew it.
		clientThread.invokeLater(() ->
		{
			restoreNaturalOrder();
			return true;
		});
	}

	@Subscribe
	public void onScriptPostFired(ScriptPostFired event)
	{
		if (event.getScriptId() == COLLECTION_LOG_DRAW_LIST_SCRIPT)
		{
			// Run after the game has finished (re)building the page, on the client thread.
			clientThread.invokeLater(() ->
			{
				applyReorder();
				return true;
			});
		}
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if (!GreenLogReorderConfig.GROUP.equals(event.getGroup()))
		{
			return;
		}
		// Reset to the game's natural layout, then re-apply whatever is still enabled, so toggling
		// an option off restores it immediately even without a redraw.
		clientThread.invokeLater(() ->
		{
			restoreNaturalOrder();
			applyReorder();
			return true;
		});
	}

	private void applyReorder()
	{
		if (client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		if (config.reorderItems())
		{
			reorderItems();
		}
		if (config.reorderPages())
		{
			reorderPages();
		}
	}

	private void restoreNaturalOrder()
	{
		if (client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		restoreItems();
		restorePages();
	}

	// --- Items: pending (faded) first, obtained (opacity 0) at the bottom of the grid. ---

	private void reorderItems()
	{
		Widget items = client.getWidget(COLLECTION_LOG_GROUP, ITEMS_CONTAINER_CHILD);
		List<Widget> entries = itemEntries(items);
		if (entries.size() < 2)
		{
			return;
		}
		List<Widget> ordered = new ArrayList<>(entries.size());
		for (Widget w : entries)
		{
			if (w.getOpacity() != 0) // un-obtained / pending
			{
				ordered.add(w);
			}
		}
		for (Widget w : entries)
		{
			if (w.getOpacity() == 0) // obtained
			{
				ordered.add(w);
			}
		}
		placeIntoSlots(ordered, sortedSlots(entries));
		items.revalidateScroll();
	}

	private void restoreItems()
	{
		Widget items = client.getWidget(COLLECTION_LOG_GROUP, ITEMS_CONTAINER_CHILD);
		List<Widget> entries = itemEntries(items);
		if (entries.isEmpty())
		{
			return;
		}
		// entries are in creation (natural) order → row-major slots reproduce the game's layout.
		placeIntoSlots(entries, sortedSlots(entries));
		items.revalidateScroll();
	}

	private static List<Widget> itemEntries(Widget items)
	{
		List<Widget> entries = new ArrayList<>();
		if (items == null)
		{
			return entries;
		}
		Widget[] children = items.getDynamicChildren();
		if (children == null)
		{
			return entries;
		}
		for (Widget w : children)
		{
			if (w != null && w.getItemId() > 0)
			{
				entries.add(w);
			}
		}
		return entries;
	}

	// --- Categories: pending first, completed (green) at the bottom of each tab's list. ---

	private void reorderPages()
	{
		for (int listChild : CATEGORY_LIST_CHILDREN)
		{
			Widget list = client.getWidget(COLLECTION_LOG_GROUP, listChild);
			List<Widget> entries = pageEntries(list);
			if (entries.size() < 2)
			{
				continue;
			}
			List<Widget> ordered = new ArrayList<>(entries.size());
			for (Widget w : entries)
			{
				if (w.getTextColor() != COMPLETED_PAGE_COLOR) // pending page
				{
					ordered.add(w);
				}
			}
			for (Widget w : entries)
			{
				if (w.getTextColor() == COMPLETED_PAGE_COLOR) // completed page
				{
					ordered.add(w);
				}
			}
			placeIntoSlots(ordered, sortedSlots(entries));
			list.revalidateScroll();
		}
	}

	private void restorePages()
	{
		for (int listChild : CATEGORY_LIST_CHILDREN)
		{
			Widget list = client.getWidget(COLLECTION_LOG_GROUP, listChild);
			List<Widget> entries = pageEntries(list);
			if (entries.isEmpty())
			{
				continue;
			}
			placeIntoSlots(entries, sortedSlots(entries));
			list.revalidateScroll();
		}
	}

	private static List<Widget> pageEntries(Widget list)
	{
		List<Widget> entries = new ArrayList<>();
		if (list == null)
		{
			return entries;
		}
		Widget[] children = list.getDynamicChildren();
		if (children == null)
		{
			return entries;
		}
		for (Widget w : children)
		{
			if (w != null && w.getText() != null && !w.getText().isEmpty())
			{
				entries.add(w);
			}
		}
		return entries;
	}

	// --- Shared layout helpers. ---

	/** The cells {@code entries} occupy (their originalX/originalY), sorted row-major. */
	private static List<int[]> sortedSlots(List<Widget> entries)
	{
		List<int[]> slots = new ArrayList<>(entries.size());
		for (Widget w : entries)
		{
			slots.add(new int[]{w.getOriginalX(), w.getOriginalY()});
		}
		slots.sort(Comparator.<int[]>comparingInt(p -> p[1]).thenComparingInt(p -> p[0]));
		return slots;
	}

	/** Drops {@code ordered} into {@code slots} position-for-position and revalidates each. */
	private static void placeIntoSlots(List<Widget> ordered, List<int[]> slots)
	{
		int n = Math.min(ordered.size(), slots.size());
		for (int i = 0; i < n; i++)
		{
			Widget w = ordered.get(i);
			int[] slot = slots.get(i);
			w.setOriginalX(slot[0]);
			w.setOriginalY(slot[1]);
			w.revalidate();
		}
	}
}
