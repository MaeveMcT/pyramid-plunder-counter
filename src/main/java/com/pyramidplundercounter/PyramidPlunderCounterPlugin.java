package com.pyramidplundercounter;

import com.google.gson.Gson;
import com.google.gson.JsonIOException;
import com.google.gson.JsonParseException;
import com.google.inject.Provides;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.events.*;
import net.runelite.api.coords.WorldPoint;
import net.runelite.client.RuneLite;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.OverlayMenuClicked;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.ui.overlay.OverlayMenuEntry;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;


@Slf4j
@PluginDescriptor(
	name = "Pyramid Plunder Counter"
)
public class PyramidPlunderCounterPlugin extends Plugin
{
	private static final int PYRAMID_PLUNDER_ROOM = 2377;
	private static final int PYRAMID_PLUNDER_TIMER = 2375;
	// Drop Chances - https://secure.runescape.com/m=news/poll-80-toa-changes--dmm-tweaks?oldschool=1
	// Room 1 = 1/4200
	// Room 2 = 1/2800
	// Room 3 = 1/1600
	// Room 4 = 1/950
	// Room 5 = 1/800
	// Room 6 = 1/750
	// Room 7 = 1/650
	// Room 8 = 1/650
	private HashMap<Integer, Double> sceptreChance = new HashMap<>();
	private HashMap<Integer, Integer> petBaseChance = new HashMap<>();
	private static final int PYRAMID_PLUNDER_REGION = 7749;
	private static final int MAX_PENDING_DOOR_TICKS = 30;
	private static final Set<Integer> PYRAMID_ENTRANCE_IDS = new HashSet<>(Arrays.asList(
		20956, 20974, 20975, // north
		20976, 20977, 20978, // east
		20979, 20987, 21251, // south
		21252, 21253, 21254, // west
		26622, 26623, 26624, 26625 // multi-locs seen by some client revisions
	));
	static final String GRAND_GOLD_CHEST_TARGET = "<col=ffff>Grand Gold Chest";
	static final String SARCOPHAGUS_TARGET = "<col=ffff>Sarcophagus";
	static final String SPEAR_TRAP = "<col=ffff>Speartrap";
	int chestLooted = 0, sarcoLooted = 0, chestSinceLastSceptre = 0, sarcoSinceLastSceptre = 0;
	double totalChance = 1;
	double dryChance = 0;
	double totalPetChance = 1;
	double petDryChance = 0;

	boolean usingChestOrSarco = false;
	boolean usingSpearTrap = false;
	boolean swarmSpawned = false;

	List<Actor> spawnedNPC = new ArrayList<>();

	@Inject
	private Client client;

	@Inject
	private PyramidPlunderCounterConfig config;

	@Inject
	private OverlayManager overlayManager;

	@Inject
	private PyramidPlunderCounterOverlay overlay;

	@Inject
	private PyramidPlunderDoorOverlay doorOverlay;

	@Inject
	private Gson GSON;
	public static File DATA_FOLDER;
	static {
		DATA_FOLDER = new File(RuneLite.RUNELITE_DIR, "pyramid-plunder-counter");
		DATA_FOLDER.mkdirs();
	}
	boolean savedOutside = false;
	boolean loadedSession = false;

	private TileObject highlightedDoor;
	private WorldPoint lastGoodDoor;
	private WorldPoint pendingDoor;
	private int pendingDoorTicks;
	private int timerAtDoorAttempt;

	@Override
	protected void startUp() throws Exception
	{
		if (client.getGameState().equals(GameState.LOGGED_IN)
			&& client.getLocalPlayer().getName() != null) {
			importData();
			loadedSession = true;
		}

		overlayManager.add(overlay);
		overlayManager.add(doorOverlay);
		lastGoodDoor = null;
		pendingDoor = null;
		highlightedDoor = null;
		sceptreChance.put(1, 1.0/4200);
		sceptreChance.put(2, 1.0/2800);
		sceptreChance.put(3, 1.0/1600);
		sceptreChance.put(4, 1.0/950);
		sceptreChance.put(5, 1.0/800);
		sceptreChance.put(6, 1.0/750);
		sceptreChance.put(7, 1.0/650);
		sceptreChance.put(8, 1.0/650);

		petBaseChance.put(1, 41355);
		petBaseChance.put(2, 29540);
		petBaseChance.put(3, 25847);
		petBaseChance.put(4, 20678);
		petBaseChance.put(5, 20678);
		petBaseChance.put(6, 20678);
		petBaseChance.put(7, 10339);
		petBaseChance.put(8, 6893);
	}

	@Override
	protected void shutDown() throws Exception
	{
		overlayManager.remove(overlay);
		overlayManager.remove(doorOverlay);
		lastGoodDoor = null;
		pendingDoor = null;
		highlightedDoor = null;

		String username = client.getLocalPlayer().getName();
		if (username != null) exportData(new File(DATA_FOLDER, username + ".json"));
	}

	@Provides
	PyramidPlunderCounterConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(PyramidPlunderCounterConfig.class);
	}

	@Subscribe
	public void onGameTick(GameTick gameTick)
	{
		updateLastGoodDoor();

		if (!loadedSession && client.getGameState().equals(GameState.LOGGED_IN)) {
			importData();
			loadedSession = true;
		}
		if (!savedOutside) {
			String username = client.getLocalPlayer().getName();
			if (username != null) {
				exportData(new File(DATA_FOLDER, username + ".json"));
				savedOutside = true;
			}
		}
	}

	@Subscribe
	public void onStatChanged(StatChanged statChanged)
	{
		if (isInPyramidPlunder()) {
			if (statChanged.getSkill() == Skill.THIEVING) {
				if (usingSpearTrap) {
					usingSpearTrap = false;
				} else if (usingChestOrSarco) {
					chestLooted += 1;
					chestSinceLastSceptre += 1;
					Double chance = sceptreChance.get(client.getVarbitValue(PYRAMID_PLUNDER_ROOM));
					totalChance *= (1-chance);
					dryChance = 1-totalChance;
					int baseChanceModifier = client.getRealSkillLevel(Skill.THIEVING) * 25;
					int realPetChance = petBaseChance.get(client.getVarbitValue(PYRAMID_PLUNDER_ROOM)) - baseChanceModifier;
					double petChance = 1.0D / realPetChance;
					totalPetChance *= (1-petChance);
					petDryChance = 1-totalPetChance;

					usingChestOrSarco = false;
					savedOutside = false;
				}
			}
			else if (usingChestOrSarco && statChanged.getSkill() == Skill.STRENGTH) {
				sarcoLooted += 1;
				sarcoSinceLastSceptre += 1;
				Double chance = sceptreChance.get(client.getVarbitValue(PYRAMID_PLUNDER_ROOM));
				totalChance *= (1-chance);
				dryChance = 1-totalChance;
				usingChestOrSarco = false;
				savedOutside = false;
			}
		}
	}

	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked menuOptionClicked)
	{
		if (PYRAMID_ENTRANCE_IDS.contains(menuOptionClicked.getId())
			&& "Enter".equalsIgnoreCase(menuOptionClicked.getMenuOption()))
		{
			pendingDoor = WorldPoint.fromScene(
				client,
				menuOptionClicked.getParam0(),
				menuOptionClicked.getParam1(),
				client.getPlane());
			pendingDoorTicks = 0;
			timerAtDoorAttempt = client.getVarbitValue(PYRAMID_PLUNDER_TIMER);
		}

		if (isInPyramidPlunder()) {
			if (menuOptionClicked.getMenuTarget().equals(SPEAR_TRAP)) {
				usingSpearTrap = true;
			}
			else if (menuOptionClicked.getMenuTarget().equals(GRAND_GOLD_CHEST_TARGET) || menuOptionClicked.getMenuTarget().equals(SARCOPHAGUS_TARGET)) {
				usingChestOrSarco = true;
			} else if (!menuOptionClicked.getMenuAction().toString().equals("CC_OP")) {
				usingChestOrSarco = false;
			}
		}
	}

	@Subscribe
	public void onNpcSpawned(NpcSpawned npcSpawned)
	{
		if (pendingDoor != null && isGuardianMummy(npcSpawned.getNpc()))
		{
			confirmPendingDoor();
		}

		if (isInPyramidPlunder()) {
			// GRAND CHEST looting was unsuccessful if a scarab swarm spawns and targets you. You still get a chance at the sceptre
			if (usingChestOrSarco && npcSpawned.getNpc().getName().equals("Scarab Swarm")) {
				spawnedNPC.add(npcSpawned.getActor());
				swarmSpawned = true;
			}
		}
	}

	@Subscribe
	public void onInteractingChanged(InteractingChanged interactingChanged)
	{
		if (isInPyramidPlunder()) {
			if (swarmSpawned && spawnedNPC.contains(interactingChanged.getSource()) && Objects.equals(interactingChanged.getTarget(), client.getLocalPlayer())) {
				swarmSpawned = false;
				chestLooted += 1;
				chestSinceLastSceptre += 1;
				Double chance = sceptreChance.get(client.getVarbitValue(PYRAMID_PLUNDER_ROOM));
				totalChance *= (1-chance);
				dryChance = 1-totalChance;
				int baseChanceModifier = client.getRealSkillLevel(Skill.THIEVING) * 25;
				int realPetChance = petBaseChance.get(client.getVarbitValue(PYRAMID_PLUNDER_ROOM)) - baseChanceModifier;
				double petChance = 1.0D / realPetChance;
				totalPetChance *= (1-petChance);
				petDryChance = 1-totalPetChance;
				spawnedNPC.clear();
			}
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		if (event.getGameState() == GameState.LOADING || event.getGameState() == GameState.LOGIN_SCREEN)
		{
			highlightedDoor = null;
		}
	}

	@Subscribe
	public void onWallObjectSpawned(WallObjectSpawned event)
	{
		considerForDoorHighlight(event.getWallObject());
	}

	@Subscribe
	public void onGameObjectSpawned(GameObjectSpawned event)
	{
		considerForDoorHighlight(event.getGameObject());
	}

	@Subscribe
	public void onWallObjectDespawned(WallObjectDespawned event)
	{
		clearIfHighlighted(event.getWallObject());
	}

	@Subscribe
	public void onGameObjectDespawned(GameObjectDespawned event)
	{
		clearIfHighlighted(event.getGameObject());
	}

	private void updateLastGoodDoor()
	{
		if (pendingDoor != null)
		{
			for (NPC npc : client.getNpcs())
			{
				if (isGuardianMummy(npc))
				{
					confirmPendingDoor();
					break;
				}
			}

			if (pendingDoor != null && timerAtDoorAttempt <= 0
				&& client.getVarbitValue(PYRAMID_PLUNDER_TIMER) > 0)
			{
				confirmPendingDoor();
			}

			if (pendingDoor != null && ++pendingDoorTicks > MAX_PENDING_DOOR_TICKS)
			{
				if (pendingDoor.equals(lastGoodDoor))
				{
					lastGoodDoor = null;
					highlightedDoor = null;
				}
				pendingDoor = null;
			}
		}

		if (config.highlightLastGoodDoor() && lastGoodDoor != null && highlightedDoor == null)
		{
			highlightedDoor = findDoorAt(lastGoodDoor);
		}
		else if (!config.highlightLastGoodDoor())
		{
			highlightedDoor = null;
		}
	}

	private static boolean isGuardianMummy(NPC npc)
	{
		return npc.getId() == NpcID.GUARDIAN_MUMMY || npc.getId() == NpcID.ANNOYED_GUARDIAN_MUMMY;
	}

	private void confirmPendingDoor()
	{
		lastGoodDoor = pendingDoor;
		pendingDoor = null;
		log.debug("Remembered good Pyramid Plunder entrance for this session: {}", lastGoodDoor);
	}

	private void considerForDoorHighlight(TileObject object)
	{
		if (config.highlightLastGoodDoor() && lastGoodDoor != null
			&& matchesDoor(object, lastGoodDoor))
		{
			highlightedDoor = object;
		}
	}

	private void clearIfHighlighted(TileObject object)
	{
		if (object == highlightedDoor)
		{
			highlightedDoor = null;
		}
	}

	private TileObject findDoorAt(WorldPoint point)
	{
		Tile[][][] tiles = client.getScene().getTiles();
		for (Tile[][] plane : tiles)
		{
			for (Tile[] row : plane)
			{
				for (Tile tile : row)
				{
					if (tile == null)
					{
						continue;
					}

					WallObject wall = tile.getWallObject();
					if (matchesDoor(wall, point))
					{
						return wall;
					}

					for (GameObject gameObject : tile.getGameObjects())
					{
						if (matchesDoor(gameObject, point))
						{
							return gameObject;
						}
					}
				}
			}
		}
		return null;
	}

	private static boolean matchesDoor(TileObject object, WorldPoint point)
	{
		return object != null && PYRAMID_ENTRANCE_IDS.contains(object.getId())
			&& point.equals(object.getWorldLocation());
	}

	TileObject getHighlightedDoor()
	{
		return highlightedDoor;
	}

	public boolean isInPyramidPlunder()
	{
		return client.getLocalPlayer() != null
				&& PYRAMID_PLUNDER_REGION == client.getLocalPlayer().getWorldLocation().getRegionID()
				&& client.getVarbitValue(PYRAMID_PLUNDER_TIMER) > 0;
	}

	@Subscribe
	public void onChatMessage(ChatMessage chatMessage)
	{
		//Player received a sceptre
		if (chatMessage.getType().equals(ChatMessageType.MESBOX) && (chatMessage.getMessage().contains("You have found the Pharaoh's Sceptre.") || chatMessage.getMessage().contains("You find a golden sceptre")))
		{
			chestSinceLastSceptre = 0;
			sarcoSinceLastSceptre = 0;
		}
	}

	private void exportData(File file) {
		if (!config.saveData()) return;

		PyramidPlunderCounterData data = new PyramidPlunderCounterData(
			chestLooted, sarcoLooted, chestSinceLastSceptre, sarcoSinceLastSceptre, totalChance, totalPetChance
		);
		try (Writer writer = new FileWriter(file)) {
            GSON.toJson(data, PyramidPlunderCounterData.class, writer);
		} catch (IOException | JsonIOException e) {
			log.error("Error while exporting Pyramid Plunder Counter data", e);
		}
	}

	private void importData() {
		if (!config.saveData()) return;

        DATA_FOLDER.mkdirs();
		String playerName = client.getLocalPlayer().getName();
        File data = new File(DATA_FOLDER, playerName + ".json");

		if (!data.exists()) {
			initializeCounterDataFile(data);
			return;
		}

		try (Reader reader = new FileReader(data)) {
			PyramidPlunderCounterData importedData = GSON.fromJson(reader, PyramidPlunderCounterData.class);
			chestLooted = importedData.getChestsLooted();
			sarcoLooted = importedData.getSarcoLooted();
			chestSinceLastSceptre = importedData.getChestSinceLastSceptre();
			sarcoSinceLastSceptre = importedData.getSarcoSinceLastSceptre();
			totalChance = importedData.getChanceOfBeingDry();
			totalPetChance = importedData.getPetChanceOfBeingDry();
			dryChance = 1 - totalChance;
			petDryChance = 1 - totalPetChance;
        } catch (IOException e) {
			log.warn("Error while reading Pyramid Plunder Counter data", e);
		} catch (JsonParseException e) {
			log.warn("Error while importing Pyramid Plunder Counter data", e);

			// the file contains invalid json, let's get rid of it
            try {
				Path sourcePath = data.toPath();
                Files.move(sourcePath, sourcePath.resolveSibling(String.format("%s-corrupt-%d.json", playerName, System.currentTimeMillis())));
				initializeCounterDataFile(data);
            } catch (IOException ex) {
				log.warn("Could not neutralize corrupted Pyramid Plunder Counter data", ex);
            }
        }
	}

	@Subscribe
	public void onOverlayMenuClicked(OverlayMenuClicked overlayMenuClicked)
	{
		OverlayMenuEntry overlayMenuEntry = overlayMenuClicked.getEntry();
		if (overlayMenuEntry.getMenuAction() == MenuAction.RUNELITE_OVERLAY
				&& overlayMenuClicked.getOverlay() == overlay)
		{
			switch (overlayMenuEntry.getTarget()) {
				case "Chests Looted":
					chestLooted = 0;
					break;
				case "Sarcophagus Looted":
					sarcoLooted = 0;
					break;
				case "Chests since last sceptre":
					chestSinceLastSceptre = 0;
					break;
				case "Sarcos since last sceptre":
					sarcoSinceLastSceptre = 0;
					break;
				case "Sceptre Chance":
					totalChance = 1.0;
					dryChance = 0.0;
					break;
				case "Pet Chance":
					totalPetChance = 1.0;
					petDryChance = 0.0;
					break;
				default:
					break;
			}
		}
	}

	private void initializeCounterDataFile(File data) {
		try (Writer writer = new FileWriter(data)) {
			GSON.toJson(new PyramidPlunderCounterData(), PyramidPlunderCounterData.class, writer);
		} catch (IOException | JsonIOException e) {
			log.warn("Error while initializing Pyramid Plunder Counter data file", e);
		}
	}
}
