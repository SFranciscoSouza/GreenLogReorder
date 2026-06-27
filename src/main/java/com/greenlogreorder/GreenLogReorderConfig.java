package com.greenlogreorder;

import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;

@ConfigGroup(GreenLogReorderConfig.GROUP)
public interface GreenLogReorderConfig extends Config
{
	String GROUP = "greenlogreorder";

	@ConfigItem(
		keyName = "reorderItems",
		name = "Reorder items",
		description = "On each collection log page, move obtained items to the bottom so the un-obtained (pending) ones show first. Nothing is hidden.",
		position = 1
	)
	default boolean reorderItems()
	{
		return true;
	}

	@ConfigItem(
		keyName = "reorderPages",
		name = "Reorder categories",
		description = "In each tab's category list, move completed (green) entries to the bottom so categories with pending items show first. Nothing is hidden.",
		position = 2
	)
	default boolean reorderPages()
	{
		return true;
	}
}
