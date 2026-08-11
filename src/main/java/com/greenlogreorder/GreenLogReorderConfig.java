package com.greenlogreorder;

import java.util.EnumSet;
import java.util.Set;
import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;

@ConfigGroup(GreenLogReorderConfig.GROUP)
public interface GreenLogReorderConfig extends Config
{
	String GROUP = "greenlogreorder";

	/**
	 * The lists this plugin can reorder. A {@code Set} of these renders in the config panel as a
	 * multi-select list (RuneLite's {@code ConfigPanel} maps {@code Set<Enum>} to a {@code JList} in
	 * multiple-selection mode), so each one can be picked or dropped independently.
	 *
	 * <p>Labels come from {@link #toString()} — RuneLite's {@code Text.titleCase} uses a custom
	 * {@code toString} when the enum provides one, and would otherwise show "Ca bosses". The stored
	 * value is the constant's {@code name()}, so relabelling here never invalidates saved settings.
	 */
	enum Surface
	{
		ITEMS("Collection log items"),
		CATEGORIES("Collection log categories"),
		CA_BOSSES("Combat achievement bosses");

		private final String label;

		Surface(String label)
		{
			this.label = label;
		}

		@Override
		public String toString()
		{
			return label;
		}
	}

	@ConfigItem(
		keyName = "surfaces",
		name = "Lists to reorder",
		description = "Which lists to reorder so uncompleted entries come first and completed (green) ones drop to the bottom. Ctrl-click to toggle one; anything left unselected keeps the game's natural order. Nothing is ever hidden.",
		position = 1
	)
	default Set<Surface> surfaces()
	{
		return EnumSet.allOf(Surface.class);
	}
}
