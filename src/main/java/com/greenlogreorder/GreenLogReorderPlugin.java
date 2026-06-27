package com.greenlogreorder;

import com.google.inject.Provides;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.ScriptID;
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
 * <h3>Why it's done the way it is</h3>
 * The collection log re-runs its draw script ({@value #COLLECTION_LOG_DRAW_LIST_SCRIPT}) on every
 * open / page switch / tab switch / scroll, rebuilding and repositioning the children. So we
 * re-apply on every fire — but:
 * <ul>
 *   <li><b>Synchronously</b> inside the {@link ScriptPostFired} handler (which already runs on the
 *       client thread). Deferring via {@code clientThread.invokeLater} would render one frame in
 *       the default order before our change lands a tick later — the flicker.</li>
 *   <li>With an <b>idempotency short-circuit</b>: if the rows are already in the wanted order we do
 *       nothing, so steady-state frames (and our own scroll updates) can't cause churn.</li>
 *   <li>With a <b>re-entrancy guard</b> in case a scroll update re-fires the draw script.</li>
 *   <li>Handling <b>scroll height explicitly</b>: each scrollable container stores its own
 *       {@code scrollHeight}; {@link Widget#revalidateScroll()} only re-lays-out using the stored
 *       value, it does not recompute it. After moving rows we {@link Widget#setScrollHeight(int)}
 *       to the real content bottom, {@code revalidateScroll()}, then run
 *       {@link ScriptID#UPDATE_SCROLLBAR} so the scrollbar handle matches — otherwise rows below
 *       the fold become unreachable and/or empty scroll space is left after the last row.</li>
 * </ul>
 *
 * <p><b>Reorder without measuring the grid:</b> each pass collects the cells the rows currently
 * occupy (their {@code originalX/originalY}), then drops the rows back into those same cells in the
 * desired order. Because we only permute rows among their own cells, the layout's extent is
 * unchanged. Restoring is the same operation with the rows left in their natural (creation-order)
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

	// Collection log interface group (InterfaceID.COLLECTION).
	private static final int COLLECTION_LOG_GROUP = 621;

	// Right-side item panel: scrollable content container + its scrollbar sibling.
	private static final int ITEMS_CONTENTS_CHILD = 37;  // InterfaceID.Collection.ITEMS_CONTENTS
	private static final int ITEMS_SCROLLBAR_CHILD = 38;  // InterfaceID.Collection.ITEMS_SCROLLBAR

	// Left category list — one scrollable text layer + its own scrollbar per tab, as
	// {textListChild, scrollbarChild}. Names per gameval InterfaceID.Collection.*_TEXT/*_SCROLLBAR.
	// (Note: 621:32 / 621:34 are *_BACKGROUND layers, NOT the text lists — do not use those.)
	private static final int[][] CATEGORY_LISTS = {
		{12, 13}, // BOSS_TEXT / BOSS_SCROLLBAR
		{16, 23}, // RAID_TEXT / RAID_SCROLLBAR
		{33, 25}, // CLUE_TEXT / CLUE_SCROLLBAR
		{36, 28}, // MINIGAME_TEXT / MINIGAME_SCROLLBAR
		{35, 30}, // OTHER_TEXT / OTHER_SCROLLBAR
	};

	// The game's "page fully completed" green used on category names (0x0DC10D).
	private static final int COMPLETED_PAGE_COLOR = 901389;

	// Item rows have an item id; un-obtained items are faded (opacity != 0), obtained ones opaque (0).
	private static final Predicate<Widget> ITEM_ROW = w -> w.getItemId() > 0;
	private static final Predicate<Widget> ITEM_PENDING = w -> w.getOpacity() != 0;
	// Category rows are single text widgets; a completed page is drawn in the completed green.
	private static final Predicate<Widget> PAGE_ROW = w -> w.getText() != null && !w.getText().isEmpty();
	private static final Predicate<Widget> PAGE_PENDING = w -> w.getTextColor() != COMPLETED_PAGE_COLOR;

	private static final Comparator<Widget> BY_POSITION =
		Comparator.comparingInt(Widget::getOriginalY).thenComparingInt(Widget::getOriginalX);

	@Inject
	private Client client;

	@Inject
	private ClientThread clientThread;

	@Inject
	private GreenLogReorderConfig config;

	// Guards against a scroll update re-entering us within the same apply pass.
	private boolean applying;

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
			// Apply synchronously: this event already runs on the client thread, and applying now
			// (before the frame is drawn) is what avoids the default-order flash.
			applyReorder();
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
		if (applying || client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		applying = true;
		try
		{
			if (config.reorderItems())
			{
				layout(ITEMS_CONTENTS_CHILD, ITEMS_SCROLLBAR_CHILD, ITEM_ROW, ITEM_PENDING, false);
			}
			if (config.reorderPages())
			{
				for (int[] list : CATEGORY_LISTS)
				{
					layout(list[0], list[1], PAGE_ROW, PAGE_PENDING, false);
				}
			}
		}
		finally
		{
			applying = false;
		}
	}

	private void restoreNaturalOrder()
	{
		if (applying || client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		applying = true;
		try
		{
			layout(ITEMS_CONTENTS_CHILD, ITEMS_SCROLLBAR_CHILD, ITEM_ROW, ITEM_PENDING, true);
			for (int[] list : CATEGORY_LISTS)
			{
				layout(list[0], list[1], PAGE_ROW, PAGE_PENDING, true);
			}
		}
		finally
		{
			applying = false;
		}
	}

	/**
	 * Reorders (or restores) the rows of one scrollable collection-log container and fixes its
	 * scroll geometry.
	 *
	 * @param containerChild the scrollable content container's child id within group 621
	 * @param scrollbarChild the container's scrollbar sibling child id within group 621
	 * @param isRow          which dynamic children are real rows (vs. decorative children)
	 * @param isPending      a row that should sort to the top (un-obtained item / uncompleted page)
	 * @param restore        true = put rows back in natural (creation) order; false = pending first
	 */
	private void layout(int containerChild, int scrollbarChild, Predicate<Widget> isRow,
		Predicate<Widget> isPending, boolean restore)
	{
		Widget container = client.getWidget(COLLECTION_LOG_GROUP, containerChild);
		if (container == null || container.isHidden())
		{
			return;
		}
		Widget[] children = container.getDynamicChildren();
		if (children == null)
		{
			return;
		}

		// Rows in creation (natural) order, and the cells they currently occupy (sorted top-left
		// to bottom-right). We only ever permute rows among these same cells.
		List<Widget> natural = new ArrayList<>();
		for (Widget w : children)
		{
			if (w != null && isRow.test(w))
			{
				natural.add(w);
			}
		}
		if (natural.size() < 2)
		{
			return;
		}
		List<Widget> current = new ArrayList<>(natural);
		current.sort(BY_POSITION);
		List<int[]> slots = new ArrayList<>(current.size());
		for (Widget w : current)
		{
			slots.add(new int[]{w.getOriginalX(), w.getOriginalY()});
		}

		List<Widget> desired;
		if (restore)
		{
			desired = natural;
		}
		else
		{
			desired = new ArrayList<>(current.size());
			for (Widget w : current)
			{
				if (isPending.test(w))
				{
					desired.add(w);
				}
			}
			for (Widget w : current)
			{
				if (!isPending.test(w))
				{
					desired.add(w);
				}
			}
		}

		// Already in the order we want (compared against the on-screen order) — do nothing, so
		// repeated draws and our own scroll updates can't cause flicker.
		if (desired.equals(current))
		{
			return;
		}

		int contentBottom = 0;
		int n = Math.min(desired.size(), slots.size());
		for (int i = 0; i < n; i++)
		{
			Widget w = desired.get(i);
			int[] slot = slots.get(i);
			w.setOriginalX(slot[0]);
			w.setOriginalY(slot[1]);
			w.revalidate();
			contentBottom = Math.max(contentBottom, slot[1] + w.getHeight());
		}

		// Fix scroll: revalidateScroll() reuses the stored scrollHeight, so set it ourselves first,
		// then resize/clamp the scrollbar handle via the game's own script.
		container.setScrollHeight(contentBottom);
		container.revalidateScroll();
		Widget scrollbar = client.getWidget(COLLECTION_LOG_GROUP, scrollbarChild);
		if (scrollbar != null)
		{
			int maxScroll = Math.max(0, contentBottom - container.getHeight());
			int scrollY = Math.max(0, Math.min(container.getScrollY(), maxScroll));
			client.runScript(ScriptID.UPDATE_SCROLLBAR, scrollbar.getId(), container.getId(), scrollY);
		}
	}
}
