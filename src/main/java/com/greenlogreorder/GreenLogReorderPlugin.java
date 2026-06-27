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
import net.runelite.api.MenuAction;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.util.Text;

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
 * <h3>Two different techniques, because the two halves work differently</h3>
 * <b>Items</b> are plain icons with no navigation, so we physically reorder them: each pass drops
 * the icons back into the cells they already occupy ({@code setOriginalX/Y} + {@code revalidate}),
 * in the desired order. Extent is preserved, so scroll geometry is untouched.
 *
 * <p><b>Categories</b> can't be reordered that way. The clickable hit-target is a separate
 * rectangle layer (e.g. {@code BOSS_BACKGROUND} 621:11), and a click routes by the clicked entry's
 * <i>child index</i> (= the page's original order), not by the label or screen position. Moving the
 * label layer (621:12) would desync the labels from where clicks route. So instead we
 * <b>relabel in place</b>: each slot's text+color is overwritten to display the page we want shown
 * there, and the click is <b>remapped</b> in {@link #onMenuOptionClicked} so it opens the page the
 * label represents.
 *
 * <p>The draw script ({@value #COLLECTION_LOG_DRAW_LIST_SCRIPT}) rebuilds the children to their
 * natural order on every open / page switch / tab switch / scroll, so we re-apply on every fire,
 * <b>synchronously</b> in the {@link ScriptPostFired} handler (which already runs on the client
 * thread). We do NOT call {@code client.runScript(...)} here — running a cs2 script from inside a
 * script event throws "scripts are not reentrant".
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

	// Right-side item panel: the scrollable content container holding the item icons.
	private static final int ITEMS_CONTENTS_CHILD = 37;  // InterfaceID.Collection.ITEMS_CONTENTS

	// Left category list — the scrollable *text label* layer per tab (one is visible at a time).
	// Names per gameval InterfaceID.Collection.*_TEXT. (621:32 / 621:34 are *_BACKGROUND layers.)
	private static final int[] CATEGORY_TEXT_CHILDREN = {
		12, // BOSS_TEXT
		16, // RAID_TEXT
		33, // CLUE_TEXT
		36, // MINIGAME_TEXT
		35, // OTHER_TEXT
	};

	// The game's "page fully completed" green used on category names (0x0DC10D).
	private static final int COMPLETED_PAGE_COLOR = 901389;

	// The left-click op on a category entry (cc_setop(1, "Check")).
	private static final String CATEGORY_OP = "Check";

	// Item rows have an item id; un-obtained items are faded (opacity != 0), obtained ones opaque (0).
	private static final Predicate<Widget> ITEM_ROW = w -> w.getItemId() > 0;
	private static final Predicate<Widget> ITEM_PENDING = w -> w.getOpacity() != 0;

	private static final Comparator<Widget> BY_POSITION =
		Comparator.comparingInt(Widget::getOriginalY).thenComparingInt(Widget::getOriginalX);

	@Inject
	private Client client;

	@Inject
	private ClientThread clientThread;

	@Inject
	private GreenLogReorderConfig config;

	// State for the currently-relabeled category list (active tab), recomputed on each draw.
	// pagePerm[slot] = the original page index displayed at that slot (used to remap clicks).
	private volatile int[] pagePerm;
	private String[] pageNaturalText;   // child i -> the page name the game drew there
	private int[] pageNaturalColor;     // child i -> the text color the game drew there
	private int pageListChild = -1;     // which CATEGORY_TEXT_CHILDREN layer we relabeled

	@Provides
	GreenLogReorderConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(GreenLogReorderConfig.class);
	}

	@Override
	protected void startUp()
	{
		clientThread.invokeLater(() ->
		{
			applyReorder();
			return true;
		});
	}

	@Override
	protected void shutDown()
	{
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
			// Apply synchronously (already on the client thread) so the reordered view is what gets
			// drawn this frame — deferring would flash the default order for one tick.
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
		clientThread.invokeLater(() ->
		{
			restoreNaturalOrder();
			applyReorder();
			return true;
		});
	}

	/**
	 * Remaps a click on a (visually relabeled) category entry to the page its label represents.
	 * The click routes by child index ({@code param0}); we rewrite it to the original index of the
	 * page currently shown at that slot, then let the normal action proceed.
	 */
	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked event)
	{
		int[] perm = pagePerm;
		if (perm == null)
		{
			return;
		}
		MenuAction action = event.getMenuAction();
		if (action != MenuAction.CC_OP && action != MenuAction.CC_OP_LOW_PRIORITY)
		{
			return;
		}
		if ((event.getParam1() >>> 16) != COLLECTION_LOG_GROUP)
		{
			return;
		}
		if (!CATEGORY_OP.equalsIgnoreCase(Text.removeTags(event.getMenuOption())))
		{
			return;
		}
		int slot = event.getParam0();
		if (slot < 0 || slot >= perm.length)
		{
			return;
		}
		int target = perm[slot];
		if (target != slot)
		{
			event.getMenuEntry().setParam0(target);
		}
	}

	private void applyReorder()
	{
		if (client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		if (config.reorderItems())
		{
			layout(ITEMS_CONTENTS_CHILD, ITEM_ROW, ITEM_PENDING, false);
		}
		if (config.reorderPages())
		{
			reorderPages();
		}
		else
		{
			clearPageState();
		}
	}

	private void restoreNaturalOrder()
	{
		if (client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		layout(ITEMS_CONTENTS_CHILD, ITEM_ROW, ITEM_PENDING, true);
		restorePages();
	}

	// --- Categories: relabel the active tab's list in place (pending pages first). ---

	private void reorderPages()
	{
		int child = activeCategoryListChild();
		if (child < 0)
		{
			clearPageState();
			return;
		}
		Widget list = client.getWidget(COLLECTION_LOG_GROUP, child);
		Widget[] rows = list == null ? null : list.getDynamicChildren();
		if (rows == null || rows.length < 2)
		{
			clearPageState();
			return;
		}

		// The game has just (re)built the list in its natural order: child i = page i.
		int n = rows.length;
		String[] names = new String[n];
		int[] colors = new int[n];
		boolean[] done = new boolean[n];
		for (int i = 0; i < n; i++)
		{
			Widget w = rows[i];
			if (w == null)
			{
				continue;
			}
			names[i] = w.getText();
			colors[i] = w.getTextColor();
			done[i] = colors[i] == COMPLETED_PAGE_COLOR;
		}

		// Desired display order: pending pages first, completed (green) last, each group stable.
		int[] perm = new int[n];
		int p = 0;
		for (int i = 0; i < n; i++)
		{
			if (!done[i])
			{
				perm[p++] = i;
			}
		}
		for (int i = 0; i < n; i++)
		{
			if (done[i])
			{
				perm[p++] = i;
			}
		}

		// Relabel each slot in place to show the page that belongs there (text + colour).
		for (int slot = 0; slot < n; slot++)
		{
			Widget w = rows[slot];
			int src = perm[slot];
			if (w == null || names[src] == null)
			{
				continue;
			}
			w.setText(names[src]);
			w.setTextColor(colors[src]);
		}

		pageNaturalText = names;
		pageNaturalColor = colors;
		pageListChild = child;
		pagePerm = perm; // published last; read by onMenuOptionClicked
	}

	private void restorePages()
	{
		if (pageListChild >= 0 && pageNaturalText != null)
		{
			Widget list = client.getWidget(COLLECTION_LOG_GROUP, pageListChild);
			Widget[] rows = list == null ? null : list.getDynamicChildren();
			if (rows != null)
			{
				int n = Math.min(rows.length, pageNaturalText.length);
				for (int i = 0; i < n; i++)
				{
					if (rows[i] != null && pageNaturalText[i] != null)
					{
						rows[i].setText(pageNaturalText[i]);
						rows[i].setTextColor(pageNaturalColor[i]);
					}
				}
			}
		}
		clearPageState();
	}

	private void clearPageState()
	{
		pagePerm = null;
		pageNaturalText = null;
		pageNaturalColor = null;
		pageListChild = -1;
	}

	/** The visible tab's category text layer, or -1 if the log isn't on a category tab. */
	private int activeCategoryListChild()
	{
		for (int child : CATEGORY_TEXT_CHILDREN)
		{
			Widget w = client.getWidget(COLLECTION_LOG_GROUP, child);
			if (w == null || w.isHidden())
			{
				continue;
			}
			Widget[] rows = w.getDynamicChildren();
			if (rows != null && rows.length >= 2)
			{
				return child;
			}
		}
		return -1;
	}

	// --- Items: physically reorder the icon grid by permuting them among their own cells. ---

	/**
	 * Reorders (or restores) the rows of one scrollable container by permuting them among the cells
	 * they already occupy. Extent is preserved, so scroll geometry is untouched. Used for the item
	 * grid (icons have no navigation click, so moving them is safe).
	 */
	private void layout(int containerChild, Predicate<Widget> isRow, Predicate<Widget> isPending, boolean restore)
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

		if (desired.equals(current))
		{
			return;
		}

		int n = Math.min(desired.size(), slots.size());
		for (int i = 0; i < n; i++)
		{
			Widget w = desired.get(i);
			int[] slot = slots.get(i);
			w.setOriginalX(slot[0]);
			w.setOriginalY(slot[1]);
			w.revalidate();
		}
	}
}
