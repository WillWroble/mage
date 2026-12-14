package mage.player.ai.encoder;

import mage.ConditionalMana;
import mage.Mana;
import mage.abilities.*;
import mage.abilities.costs.Cost;
import mage.abilities.costs.Costs;
import mage.abilities.costs.mana.ManaCost;
import mage.abilities.costs.mana.ManaCosts;
import mage.abilities.effects.Effect;
import mage.abilities.keyword.KickerAbility;
import mage.cards.Card;
import mage.cards.Cards;
import mage.cards.SplitCard;
import mage.choices.Choice;
import mage.constants.CardType;
import mage.constants.SubType;
import mage.constants.Zone;
import mage.counters.Counters;
import mage.game.Exile;
import mage.game.ExileZone;
import mage.game.Game;
import mage.game.Graveyard;
import mage.game.command.CommandObject;
import mage.game.command.Commander;
import mage.game.command.Emblem;
import mage.game.permanent.Battlefield;
import mage.game.permanent.Permanent;
import mage.game.stack.SpellStack;
import mage.game.stack.StackObject;
import mage.players.ManaPool;
import mage.players.Player;
import mage.players.PlayerImpl;
import mage.target.Target;
import mage.target.Targets;
import mage.util.CardUtil;
import mage.watchers.Watcher;
import mage.watchers.common.CastSpellLastTurnWatcher;
import mage.watchers.common.CreatedTokenWatcher;
import mage.watchers.common.PlayerGainedLifeWatcher;
import mage.watchers.common.PlayerLostLifeWatcher;
import org.apache.log4j.Logger;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

import static mage.player.ai.encoder.FeatureGraph.*;
import static mage.target.TargetImpl.STOP_CHOOSING;

/**
 * Global sparse state hasher for deep learning and MCTS validation
 * @author WillWroble
 *
 */

public class StateEncoder {
    public FeatureMap featureMap = new FeatureMap();
    protected static Logger logger = Logger.getLogger(StateEncoder.class);
    public boolean perfectInfo = true;
    public FeatureGraph featureGraph = new FeatureGraph();

    public List<LabeledState>  labeledStates = new ArrayList<>();




    private static final int  TABLE_SIZE        = Integer.MAX_VALUE;                // hash bins
    private static final long GLOBAL_SEED       = 0x9E3779B185EBCA87L;      // fixed reproducible seed
    private static final String BLOCKING_MESSAGE = "choose which creature to block for {this}:Choose a target:attacking creature";






    private void processManaCosts(ManaCosts<ManaCost> manaCost, UUID parentId) {
        addNumericLeaf("ManaValue", manaCost.manaValue(), parentId);
        for(ManaCost mc : manaCost) {
            addLeaf(mc.getText(), parentId);
        }
    }
    private void processCosts(Costs<Cost> costs, ManaCosts<ManaCost> manaCosts, UUID parentId) {

        if(manaCosts != null && !manaCosts.isEmpty()) processManaCosts(manaCosts, parentId);
        if(costs == null || costs.isEmpty()) return;
        for(Cost cc : costs) {
            addLeaf(cc.getText(), parentId);
        }
    }
    private void processAbility(Ability a, Game game, UUID parentId) {

        Costs<Cost> c = a.getCosts();
        ManaCosts<ManaCost> mcs = a.getManaCostsToPay();
        if(!c.isEmpty() || !mcs.isEmpty()) {
            processCosts(c, mcs, parentId);
        }
        for(Mode m : a.getModes().getAvailableModes(a, game)) {
            for(Effect e : m.getEffects()) {
                addLeaf(cleanString(e.getText(m)), parentId);
            }
        }
        //process watchers
        for (Watcher w : a.getWatchers()) {
            if(w.conditionMet()) addLeaf(w.getKey(), parentId);
        }
    }
    private void processActivatedAbility(ActivatedAbility aa, Game game, UUID parentId) {

        processAbility(aa, game, parentId);
        if(aa.isManaAbility()) addLeaf("ManaAbility", parentId);
        try {
            UUID controllerId = aa.getControllerId();
            if (controllerId != null && aa.copy().canActivate(controllerId, game).canActivate()) {
                addLeaf("CanActivate", parentId);
            }
        } catch (Exception e) {
            logger.warn("failed activation check in encoder: " + aa);
        }
    }
    private void processTriggeredAbility(TriggeredAbility ta, Game game, UUID parentId) {

        processAbility(ta, game, parentId);

        if(!ta.checkTriggeredLimit(game)) addLeaf("ReachedTriggerLimit", parentId);
        if(ta.checkUsedAlready(game)) addLeaf("UsedAlready", parentId);
        if(ta.getTriggerEvent() != null) addLeaf(ta.getTriggerEvent().getType().name(), parentId);

    }
    //encodes only static features of card, see permanents for dynamic feature encoding
    private void processCard(Card c, Game game, UUID parentId) {

        //owner
        addEdge(parentId, c.getOwnerId(), "owner");
        //process counters (suspend is the only non-permanent dynamic feature I can think of)
        Counters counters = c.getCounters(game);
        for (String counterName : counters.keySet()) {
            addNumericLeaf(counterName, counters.get(counterName).getCount(), parentId);
        }
        //static attribute of card, TYPE.PERM is for actual permanents on the battlefield
        if(c.isPermanent()) {
            addLeaf("PermanentType", parentId, "static");
        }
        //add types
        for (CardType ct : c.getCardType()) {
            addLeaf(ct.name(), parentId, "static");
        }
        //add color
        if(c.getColor().isRed()) addLeaf("RedCard", parentId);
        if(c.getColor().isWhite()) addLeaf("WhiteCard", parentId);
        if(c.getColor().isBlack()) addLeaf("BlackCard", parentId);
        if(c.getColor().isGreen()) addLeaf("GreenCard", parentId);
        if(c.getColor().isBlue()) addLeaf("BlueCard", parentId);
        if(c.getColor().isColorless()) addLeaf("ColorlessCard", parentId);
        if(c.getColor().isMulticolored()) addLeaf("MultiColored", parentId);

        //add subtypes
        for (SubType st : c.getSubtype()) {
            if(!st.name().isEmpty()) addLeaf(st.name(), parentId,  "static");
        }
        ManaCosts<ManaCost> mc = c.getManaCost();
        processManaCosts(mc, parentId);

    }

    private void processPermBattlefield(Permanent p, Game game, UUID playerId, UUID parentId) {
        //process as card
        processCardInZone(p, Zone.BATTLEFIELD, game, parentId);
        //add controller edge
        addEdge(parentId, p.getControllerId(), "controller");

        addLeaf(p.getMainCard().getName(), parentId,  "static");
        //is tapped?
        if(p.isTapped()) addLeaf("Tapped", parentId);

        //dynamic effects
        for (CardType ct : p.getCardType(game)) {
            addLeaf(ct.name(), parentId);
        }
        for (SubType st : p.getSubtype(game)) {
            addLeaf(st.name(),  parentId);
        }
        if(p.getMainCard().getColor().isRed()) addLeaf("RedCard", parentId, "static");
        if(p.getMainCard().getColor().isWhite()) addLeaf("WhiteCard", parentId, "static");
        if(p.getMainCard().getColor().isBlack()) addLeaf("BlackCard", parentId, "static");
        if(p.getMainCard().getColor().isGreen()) addLeaf("GreenCard", parentId, "static");
        if(p.getMainCard().getColor().isBlue()) addLeaf("BlueCard", parentId, "static");
        if(p.getMainCard().getColor().isColorless()) addLeaf("ColorlessCard", parentId, "static");
        if(p.getMainCard().getColor().isMulticolored()) addLeaf("MultiColored", parentId, "static");

        //dynamic abilities
        List<Ability> abilities = p.getAbilities(game);
        if(!abilities.isEmpty()) {
            for(Ability a : abilities) {
                if(addNode(FeatureGraph.Node.Type.ABILITY, cleanString(a.toString()), a.getId())) {
                    if (a instanceof TriggeredAbility) {
                        processTriggeredAbility((TriggeredAbility) a, game, a.getId());
                    } else if (a instanceof ActivatedAbility) {
                        processActivatedAbility((ActivatedAbility) a, game, a.getId());
                    } else {
                        processAbility(a, game, a.getId());
                    }
                }
                addEdge(a.getId(), parentId, "source");
            }
        }

        //process attachments
        List<UUID> attachments = p.getAttachments();
        if(attachments != null && !attachments.isEmpty()) {
            for (UUID id : attachments) {
                Permanent attachment = game.getPermanent(id);
                if(attachment == null) continue;
                //perms will always be filled in normal iteration
                addNode(FeatureGraph.Node.Type.PERMANENT, attachment.getName(), id);
                addEdge(parentId, id, "attachment");
            }
        }
        //process imprinted
        List<UUID> imprinted = p.getImprinted();
        if(imprinted != null && !imprinted.isEmpty()) {
            for (UUID id : imprinted) {
                Card imprintedCard = game.getCard(id);
                if(imprintedCard == null) continue;
                addNode(FeatureGraph.Node.Type.CARD, imprintedCard.getName(), id);
                addEdge(parentId, id, "imprinted");
            }
        }
        //paired
        Card pairedCard = (Card) p.getPairedCard();
        if(pairedCard != null) {
            addNode(FeatureGraph.Node.Type.CARD, pairedCard.getName(), pairedCard.getId());
            addEdge(parentId, pairedCard.getId(), "paired");
        }
        //process special exile zone (oblivion ring effect)
        UUID exileId = CardUtil.getExileZoneId(game, p.getId(), p.getZoneChangeCounter(game));
        ExileZone exileZone = game.getExile().getExileZone(exileId);

        if (exileZone != null) {
            processExileZone(exileZone, game, exileZone.getName(), parentId);
        }


        //TODO soulbond, banding


        //unique flags
        if(p.isFlipped()) addLeaf("flipped", parentId);
        if(p.isHarnessed()) addLeaf("harnessed", parentId);
        if(p.isSolved()) addLeaf("solved", parentId);
        if(p.isSuspected()) addLeaf("suspected", parentId);
        if(p.isRingBearer()) addLeaf("RingBearer", parentId);
        if(p.isRenowned()) addLeaf("Renowned", parentId);
        if(p.isMonstrous()) addLeaf("Monstrous", parentId);
        if(p.isCloaked()) addLeaf("Cloaked", parentId);
        if(p.isDisguised()) addLeaf("disguised", parentId);
        if(p.isMorphed()) addLeaf("morphed", parentId);
        if(p.isLeftDoorUnlocked()) addLeaf("Room-LeftDoor", parentId);
        if(p.isRightDoorUnlocked()) addLeaf("Room-RightDoor",parentId);


        if(p.isCreature(game)) {
            if(p.hasSummoningSickness()) addLeaf("SummoningSick", parentId);
            if(p.canAttack(game.getOpponent(playerId).getId(), game)) addLeaf("CanAttack", parentId);
            if(p.canBlockAny(game)) addLeaf("CanBlock", parentId);
            if(p.isPassedInCombat()) addLeaf("PassedInCombat", parentId);
            if(p.isAttacking()) {
                addLeaf("Attacking", parentId);
                UUID defender = game.getCombat().getDefenderId(p.getId());
                processTarget(defender, game, parentId, "defender");
                for(UUID blockerId : game.getCombat().findGroup(p.getId()).getBlockers()) {
                    Permanent blocker  = game.getPermanent(blockerId);
                    addNode(FeatureGraph.Node.Type.PERMANENT, blocker.getName(), blocker.getId());
                    addEdge(blocker.getId(), parentId, "blocked");
                }
            }
            addNumericLeaf("Damage", p.getDamage(), parentId);
            addNumericLeaf("Power", p.getPower().getValue(), parentId);
            addNumericLeaf("Toughness", p.getToughness().getValue(), parentId);
        }
    }
    private void processCardInZone(Card c, Zone z, Game game, UUID parentId) {

        //process as card (static features)
        processCard(c, game, parentId);
        addLeaf(z.name(), parentId, "zone");


        Abilities<Ability> allAbilities = c.getAbilities(game);
        if (c instanceof SplitCard) {
            SplitCard split = (SplitCard) c;
            allAbilities = allAbilities.copy();
            allAbilities.addAll(split.getLeftHalfCard().getAbilities(game));
            allAbilities.addAll(split.getRightHalfCard().getAbilities(game));
        }
        //static abilities
        for (StaticAbility sa : allAbilities.getStaticAbilities(z)) {
            addNode(FeatureGraph.Node.Type.ABILITY, cleanString(sa.toString()), sa.getId());
            processAbility(sa, game, sa.getId());
            addEdge(sa.getId(), parentId, "source");
        }
        //activated abilities
        for(ActivatedAbility aa : allAbilities.getPlayableAbilities(z)) {
            addNode(FeatureGraph.Node.Type.ABILITY, cleanString(aa.toString()), aa.getId());
            processActivatedAbility(aa, game, aa.getId());
            addEdge(aa.getId(), parentId, "source");
        }
        //triggered abilities
        for(TriggeredAbility ta : allAbilities.getTriggeredAbilities(z)) {
            addNode(FeatureGraph.Node.Type.ABILITY, cleanString(ta.toString()), ta.getId());
            processTriggeredAbility(ta, game, ta.getId());
            addEdge(ta.getId(), parentId, "source");

        }
        //cards castable from graveyard/exile through a permission effect (Case of the Uneaten Feast, warp recast, impulse draw):
        if (z == Zone.GRAVEYARD || z == Zone.EXILED) {
            for (ActivatedAbility aa : allAbilities.getActivatedAbilities(Zone.HAND)) {
                if (aa instanceof SpellAbility || aa instanceof PlayLandAbility) {
                    addNode(FeatureGraph.Node.Type.ABILITY, cleanString(aa.toString()), aa.getId());
                    processActivatedAbility(aa, game, aa.getId());
                    addEdge(aa.getId(), parentId, "source");
                }
            }
        }
    }
    private void processBattlefield(Battlefield bf, Game game, UUID playerId) {
        List<Permanent> permanents = bf.getAllActivePermanents(playerId);
        addNumericLeaf("BattlefieldSize", permanents.size(), playerId);
        for (Permanent p : permanents) {
            addNode(FeatureGraph.Node.Type.PERMANENT, p.getName(), p.getId());
            processPermBattlefield(p, game, playerId, p.getId());
        }
    }
    private void processGraveyard(Graveyard gy, Game game, UUID playerId) {
        addNumericLeaf("GraveyardSize", gy.getCards(game).size(), playerId);
        for (Card c : gy.getCardsSorted(game)) {
            addNode(FeatureGraph.Node.Type.CARD, c.getName(), c.getId());
            processCardInZone(c, Zone.GRAVEYARD, game, c.getId());
        }
    }
    private void processHand(Cards hand, Game game) {
        for (Card c : hand.getCardsSorted(game)) {
            addNode(FeatureGraph.Node.Type.CARD, c.getName(), c.getId());
            processCardInZone(c, Zone.HAND, game, c.getId());
        }
    }
    private void processTarget(UUID target, Game game, UUID parentId, String edge) {
        if(game.getPermanent(target) != null) {
            addNode(FeatureGraph.Node.Type.PERMANENT, game.getEntityName(target), target);
            addEdge(parentId, target, edge);
        } else if (game.getPlayer(target) != null) {
            addNode(FeatureGraph.Node.Type.PLAYER, game.getEntityName(target), target);
            addEdge(parentId, target, edge);
        } else if (game.getStack().getStackObject(target) != null) {
            addNode(FeatureGraph.Node.Type.STACK_OBJECT, cleanString(game.getStack().getStackObject(target).toString()), target);
            addEdge(parentId, target, edge);
        } else if (game.getCard(target) != null) {
            addNode(FeatureGraph.Node.Type.CARD, game.getEntityName(target), target);
            addEdge(parentId, target, edge);
        } else if (target == null || !target.equals(STOP_CHOOSING)) {
            logger.warn("unknown target type");
        }
    }
    private void processStackObject(StackObject so, Game game, UUID playerId, UUID parentId) {
        //if(so.getControllerId().equals(playerId)) addLeaf("isController", parentId);
        addEdge(parentId, so.getControllerId(), "controller");
        Ability sa = so.getStackAbility();
        Card sourceCard = game.getCard(sa.getSourceId());
        if(sourceCard != null) {
            //process as card
            if (addNode(Node.Type.CARD, sourceCard.getName(), sourceCard.getId())) {
                processCardInZone(sourceCard, Zone.STACK, game, sourceCard.getId());
            }
            addEdge(parentId, sourceCard.getId(), "CardSource");
        }
        addLeaf(sa.getRule(), parentId);

        Targets myTargets = sa.getTargets();
        if(!myTargets.isEmpty()) {
            int i = 0;
            for (Target target : myTargets) {
                for (UUID id : target.getTargets()) {
                    processTarget(id, game, parentId, "TARGET@"+ i);
                }
                i++;
            }
        }
        //kicker
        int totalKicks = KickerAbility.getKickedCounter(game, sa);
        addNumericLeaf("Kicks", totalKicks, parentId);
        //cost tags
        Map<String, Object> tags = CardUtil.getSourceCostsTagsMap(game, sa);
        if (tags != null && !tags.isEmpty()) {
            for(String tag : tags.keySet()) {
                Object v = tags.get(tag);
                addNumericLeaf(tag + "_CostTag", (v instanceof Integer) ? (Integer) v : 1, parentId);
            }
        }
        //modes
        List<UUID> selectedModes = sa.getModes().getSelectedModes();
        if (selectedModes != null && !selectedModes.isEmpty() && sa.getModes().size()>1) {
            //selected modes
            for(UUID id : selectedModes) {
                Mode m = sa.getModes().get(id);
                for(Effect e : m.getEffects()) {
                    addLeaf(cleanString(e.getText(m)), parentId);
                }
            }
        }
        //variable cost
        int xValue = CardUtil.getSourceCostsTag(game, sa, "X", 0);
        addNumericLeaf("XValue", xValue, parentId);

    }
    private void processStack(SpellStack stack, Game game, UUID playerId) {
        addNumericLeaf("StackSize", stack.size(), FeatureGraph.GAME_ROOT_ID);
        Iterator<StackObject> itr = stack.iterator();
        StackObject so;
        int depth=0;
        while(itr.hasNext()) {
            depth++;
            so = itr.next();
            addNode(FeatureGraph.Node.Type.STACK_OBJECT, cleanString(so.toString()), so.getId());
            addNumericLeaf("Depth", depth, so.getId());
            processStackObject(so, game, playerId, so.getId());
        }
    }
    private void processExileZone(ExileZone exileZone, Game game, String zName, UUID sourceId) {
        for (Card c : exileZone.getCardsSorted(game)) {
            addNode(FeatureGraph.Node.Type.CARD, c.getName(), c.getId());
            processCardInZone(c, Zone.EXILED, game, c.getId());
            addLeaf(zName, c.getId(), "ExileZone");
            if(sourceId != null) {
                addEdge(sourceId, c.getId(), "ExileSource");
            }
        }
    }
    private void processExile(Exile exile, Game game) {

        for (ExileZone ez : exile.getExileZones()) {
            processExileZone(ez, game, ez.getName(), null);
        }
    }
    private void processMana(Mana mana, Game game, String condition, UUID parentId) {
        addNumericLeaf("GreenMana"+condition, mana.getGreen(), parentId);
        addNumericLeaf("RedMana"+condition, mana.getRed(), parentId);
        addNumericLeaf("BlueMana"+condition, mana.getBlue(), parentId);
        addNumericLeaf("WhiteMana"+condition, mana.getWhite(), parentId);
        addNumericLeaf("BlackMana"+condition, mana.getBlack(), parentId);
        addNumericLeaf("ColorlessMana"+condition, mana.getColorless(), parentId);
    }
    private void processManaPool(ManaPool mp, Game game, UUID parentId) {
        processMana(mp.getMana(), game, "", parentId);

        List<ConditionalMana> conditionalMana = mp.getConditionalMana();
        if(conditionalMana != null && !conditionalMana.isEmpty()) {
            for(ConditionalMana condMana : conditionalMana) {
                processMana(condMana, game, "_" + condMana.getConditionString(), parentId);
            }
        }
    }
    private void processCommandZone(Game game, UUID playerId) {
        // Command zone
        for (CommandObject co : game.getState().getCommand()) {
            if (co instanceof Emblem) {
                Emblem emblem = (Emblem) co;
                if (playerId.equals(emblem.getControllerId())) {
                    // Emblems mainly have continuous/static abilities
                    for (Ability a : emblem.getAbilities()) {
                        addNode(FeatureGraph.Node.Type.ABILITY, cleanString(a.toString()), a.getId());
                        processAbility(a, game, a.getId());
                        addEdge(a.getId(), playerId, "source");
                    }
                }
            }
            if(co instanceof Commander) {
                Commander commander = (Commander) co;
                if (playerId.equals(commander.getControllerId())) {
                    addNode(FeatureGraph.Node.Type.CARD, commander.getName(), commander.getId());
                    processCard(commander.getSourceObject(), game, commander.getId());
                    addLeaf(Zone.COMMAND.name(), commander.getId(), "zone");
                    for (Ability a : commander.getAbilities()) {
                        addNode(FeatureGraph.Node.Type.ABILITY, cleanString(a.toString()), a.getId());
                        processAbility(a, game, a.getId());
                        addEdge(a.getId(), commander.getId(), "source");
                    }
                }
            }
        }

        // Helper emblems (some emblems can be mirrored here)
        for (Emblem emblem : game.getState().getHelperEmblems()) {
            if (playerId.equals(emblem.getControllerId())) {
                for (Ability a : emblem.getAbilities()) {
                    if(addNode(FeatureGraph.Node.Type.ABILITY, cleanString(a.toString()), a.getId())) {
                        processAbility(a, game, a.getId());
                    }
                    addEdge(a.getId(), playerId, emblem.getName());
                }
            }
        }
        //TODO: companions
    }
    private void processWatchers(Game game, UUID playerId, UUID parentId) {
        // Storm / spells cast counts
        CastSpellLastTurnWatcher stormW = game.getState().getWatcher(CastSpellLastTurnWatcher.class);
        if (stormW != null) {
            addNumericLeaf("SpellsCastThisTurn", stormW.getAmountOfSpellsPlayerCastOnCurrentTurn(playerId), parentId);
        }
        // Life gained this turn
        PlayerGainedLifeWatcher lifeW = game.getState().getWatcher(PlayerGainedLifeWatcher.class);
        if (lifeW != null) {
            addNumericLeaf("LifeGainedThisTurn", lifeW.getLifeGained(playerId), parentId);
        }
        // Life lost this turn
        PlayerLostLifeWatcher lossW = game.getState().getWatcher(PlayerLostLifeWatcher.class);
        if (lossW != null) {
            addNumericLeaf("LifeLostThisTurn", lossW.getLifeLost(playerId), parentId);
        }
        // Tokens created this turn
        CreatedTokenWatcher tokenW = game.getState().getWatcher(CreatedTokenWatcher.class);
        if (tokenW != null) {
            addNumericLeaf("TokensCreatedThisTurn", CreatedTokenWatcher.getPlayerCount(playerId, game), parentId);
        }
    }
    private void processMicroDecisions(Game game, UUID playerId, UUID parentId) {
        Player myPlayer = game.getPlayer(playerId);
        int i = 0;
        //current targets selected for when it's in the middle selecting multiple targets
        Map<UUID, Integer> targetCount = new HashMap<>();
        for(UUID targetID : myPlayer.getPlayerHistory().targetSequence) {
            targetCount.put(targetID, targetCount.getOrDefault(targetID, 0) + 1);
            processTarget(targetID, game, parentId, "TARGET@"+targetCount.get(targetID));
            i++;
        }
        //current choices selected for when it's in the middle selecting multiple choices
        i = 0;
        for(String choice : myPlayer.getPlayerHistory().choiceSequence) {
            addNumericLeaf(choice, i++, parentId);
        }
        //current choices selected for when it's in the middle selecting multiple choices
        i = 0;
        for(Boolean use : myPlayer.getPlayerHistory().useSequence) {
            addNumericLeaf(use.toString(), i++, parentId);
        }
        //current choices selected for when it's in the middle selecting multiple choices
        i = 0;
        for(Integer num : myPlayer.getPlayerHistory().numSequence) {
            addNumericLeaf(num.toString(),  i++, parentId);
        }
    }
    private void processPlayer(Game game, UUID decisionPlayerId, UUID playerId) {
        Player myPlayer = game.getPlayer(playerId);

        if(myPlayer.isInPayManaMode()) addLeaf("InPayManaMode", playerId);
        if(((PlayerImpl)myPlayer).isActivating) addLeaf("Activating", playerId);

        //micro decision state
        processMicroDecisions(game, playerId, playerId);

        //pass ability (for policy net)
        addNode(FeatureGraph.Node.Type.ABILITY, "PassAbility", PASS_ABILITY_ID);




        if(game.isActivePlayer(playerId)) addLeaf("IsActivePlayer", playerId);
        if(decisionPlayerId.equals(playerId)) addLeaf("IsDecisionPlayer", playerId);
        addNumericLeaf("LifeTotal", myPlayer.getLife(), playerId);
        if(myPlayer.canPlayLand() && game.isActivePlayer(playerId)) addLeaf("CanPlayLand", playerId);


        //library
        addNumericLeaf("LibrarySize", myPlayer.getLibrary().size(), playerId);
        //TODO: revealed cards

        //attachments
        List<UUID> attachments = myPlayer.getAttachments();
        if(attachments != null && !attachments.isEmpty()) {
            for(UUID id : attachments) {
                if(game.getPermanent(id) != null) {
                    addNode(FeatureGraph.Node.Type.PERMANENT, game.getPermanent(id).getName(), id);
                    addEdge(playerId, id, "attachment");
                }
            }
        }
        //counters
        Counters counters = myPlayer.getCountersAsCopy();
        for (String counterName : counters.keySet()) {
            addNumericLeaf(counterName, counters.get(counterName).getCount(), playerId);
        }

        //mana pool
        processManaPool(myPlayer.getManaPool(), game, playerId);

        //graveyard
        Graveyard gy = myPlayer.getGraveyard();
        processGraveyard(gy, game, playerId);

        //hand
        Cards hand = myPlayer.getHand();
        addNumericLeaf("HandSize", hand.size(), playerId);
        if(playerId.equals(decisionPlayerId) || perfectInfo) { //keep perspective
            processHand(hand, game);
        }

        //command zone
        processCommandZone(game, playerId);

        //global watchers
        processWatchers(game, playerId, playerId);

        //battlefield
        Battlefield bf = game.getBattlefield();
        processBattlefield(bf, game, playerId);

        //TODO dungeons
    }
    /**
     * vectorizes (hashes) the entire game state in a neural network-learnable way. These vectors are massive and sparse -
     * they are designed to have redundant features masked before training and used with a massive embedding bag in pytorch
     * @param game S
     * @param decisionPlayerId the player who is making the decision at this state
     * @param decisionType type of decision being made at this state (choose_target, choose_use, choose etc.)
     * @param decisionsText informative context about the micro decision being made to be hashed as its own feature for the network
     * @param options additional revealed cards for targeting decisions (ie scry)
     * @param decisionSource source object of current decision if available
     * @param triggeredAbilities if the decision is to order triggered abilities these are the options
     * @param choice if this is a discrete choice these are the choice options (ie chooseColor, chooseType etc)
     * @return compressed graph representation of game state
     */
    public synchronized FeatureGraph processState(Game game, UUID decisionPlayerId, ActionEncoder.ActionType decisionType, String decisionsText, Set<UUID> options, UUID decisionSource, List<TriggeredAbility> triggeredAbilities, Choice choice, int range) {
        featureGraph.clear();
        //globals
        if(game.getPhase() != null) {
            addLeaf(game.getTurnStepType().toString(), GAME_ROOT_ID); //phases
        }
        if(game.hasDayNight()) {
            if(game.checkDayNight(true)) {
                addLeaf("DayTime", GAME_ROOT_ID);
            }
            if(game.checkDayNight(false)) {
                addLeaf("NightTime", GAME_ROOT_ID);
            }
        }
        //turn number
        addNumericLeaf("TurnNumber", game.getTurnNum(), GAME_ROOT_ID);
        //decision type
        addLeaf(decisionType.toString(), GAME_ROOT_ID);
        //decision state
        addLeaf(cleanString(decisionsText), GAME_ROOT_ID);
        //empty target flag for policy net
        addNode(FeatureGraph.Node.Type.CARD, "StopChoosing", STOP_CHOOSING);



        //each player
        addNode(FeatureGraph.Node.Type.PLAYER, "player", decisionPlayerId);
        UUID opponentId = game.getOpponent(decisionPlayerId).getId();
        addNode(FeatureGraph.Node.Type.PLAYER, "player", opponentId);
        //PlayerA
        processPlayer(game, decisionPlayerId, decisionPlayerId);
        //PlayerB
        processPlayer(game, decisionPlayerId, opponentId);

        //exiled
        processExile(game.getExile(), game);


        //stack
        processStack(game.getStack(), game, decisionPlayerId);

        if(decisionSource != null && game.getCard(decisionSource) != null) {
            Card card = game.getCard(decisionSource);
            addNode(FeatureGraph.Node.Type.CARD, card.getName(), card.getId());
            addEdge(GAME_ROOT_ID, card.getId(), "DecisionSource");
        }

        //additional options
        if(options != null) {
            for (UUID c : options) {
                Card card = game.getCard(c);
                if (card != null && addNode(FeatureGraph.Node.Type.CARD, card.getName(), c)) {
                    processCard(card, game, c);
                }
                if(featureGraph.containsKey(c)) {
                    if (decisionSource != null && game.getCard(decisionSource) != null) {
                        addEdge(c, decisionSource, "CandidateChoice");
                    } else {
                        addEdge(c, GAME_ROOT_ID, "CandidateChoice");
                    }
                }
            }
        }
        if(choice != null) {
            if(!choice.getKeyChoices().isEmpty()) {
                for (String option : choice.getKeyChoices().keySet()) {
                    UUID id = stringToUUID(option+"Choice");
                    addNode(Node.Type.ABILITY, option+"Name", id);
                    addLeaf("KeyChoice", id);
                    addEdge(GAME_ROOT_ID, id, "KeyChoicePile");
                }
            } else {
                for (String option : choice.getChoices()) {
                    UUID id = stringToUUID(option+"Choice");
                    addNode(Node.Type.ABILITY, option+"Name", id);
                    addLeaf("Choice", id);
                    addEdge(GAME_ROOT_ID, id, "ChoicePile");
                }
            }
        }
        if(range != -1) {
            for (int i = 0; i < range; i++) {
                String name = "Amount@"+i;
                UUID id = stringToUUID(name);
                addNode(Node.Type.ABILITY, name+"Name", id);
                addLeaf("AmountChoice", id);
                addEdge(GAME_ROOT_ID, id, "AmountPile");
            }
        }
        if(triggeredAbilities != null) {
            for (TriggeredAbility ta: triggeredAbilities) {
                addNode(Node.Type.ABILITY, cleanString(ta.toString()), ta.getId());
                processTriggeredAbility(ta, game, ta.getId());
                if(featureGraph.containsKey(ta.getSourceId())) {
                    addEdge(ta.getId(), ta.getSourceId(), "source");
                }
                addEdge(GAME_ROOT_ID, ta.getId(), "TriggerOrderOptionPile");
            }
        }


        return new FeatureGraph(featureGraph);

    }
    public synchronized FeatureGraph processState(Game game, UUID decisionPlayerId, ActionEncoder.ActionType decisionType, String decisionsText) {
        return processState(game, decisionPlayerId, decisionType, decisionsText, null, null, null, null, -1);
    }
    public synchronized FeatureGraph processState(Game game, UUID actingPlayerID) {
        return processState(game, actingPlayerID, ActionEncoder.ActionType.PRIORITY,"priority", null, null, null, null, -1);
    }

    public void addLabeledState(FeatureGraph state, Map<UUID, Integer> actionMap, double score, ActionEncoder.ActionType actionType, boolean isPlayer, Game game, UUID playerId) {
        LabeledState newState = new LabeledState(state, actionMap, score, actionType, isPlayer);
        labeledStates.add(newState);
    }
    //private String featureName;
    public static boolean useFeatureMap = false;

    public boolean addNode(FeatureGraph.Node.Type type, String name,  UUID id) {
        if(featureGraph.containsKey(id)) {
            return false;
        }
        int hash = indexFor(hash64(type.name()));
        FeatureGraph.Node newNode = new FeatureGraph.Node(type.name(), hash);
        featureGraph.put(id, newNode);
        addLeaf(name, id, "name");
        return true;
    }
    public void addEdge(UUID parentId, UUID childId, String edge) {
        if(!featureGraph.containsKey(parentId)) {
            logger.error("missing parent for addEdge");
            return;
        }
        if(!featureGraph.containsKey(childId)) {
            logger.error("missing child for addEdge");
            return;
        }
        featureGraph.get(parentId).children.put(childId, edge);
    }
    public void addLeaf(String name, UUID parentId) {
        if(name == null) {
            name = "Null";
        }
        addLeaf(name, parentId, "NONE");
    }
    public void addLeaf(String name, UUID parentId, String edge) {
        if(name == null) {
            name = "Null";
        }
        UUID id = stringToUUID(name);
        int hash = indexFor(hash64(name));
        if(!featureGraph.containsKey(id)) {
            FeatureGraph.Node newNode = new FeatureGraph.Node(name, hash);
            featureGraph.put(id, newNode);
        }
        if(parentId != null) {
            Node parent = featureGraph.get(parentId);
            if(parent != null) {
                parent.children.put(id, edge);
            }
        }
        if(useFeatureMap) {
            featureMap.addFeature(name, hash);
        }
    }
    public void addNumericLeaf(String name, int num, UUID parentId) {
        addNumericLeaf(name, num, parentId, "NONE");
    }
    public void addNumericLeaf(String name, int num, UUID parentId, String edge) {
        if(name == null) {
            name = "Null";
        }
        int hash = indexFor(hash64(name));
        UUID key = stringToUUID(name+"@"+num);
        if(!featureGraph.containsKey(key)) {
            FeatureGraph.Node newNode = new FeatureGraph.Node(name, hash, num);
            featureGraph.put(key, newNode);
        }
        if(parentId != null) {
            Node parent = featureGraph.get(parentId);
            if(parent != null) {
                parent.children.put(key, edge);
            } else {
                logger.error("missing parent reference for " + name);
            }
        }
        if(useFeatureMap) {
            featureMap.addFeature(name, hash);
        }
    }

    public static int indexFor(long h) {
        if (h < 0) h = -h;
        return (int) (h % TABLE_SIZE);
    }
    public static long hash64(String s) {
        byte[] data = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        long h = mix64(GLOBAL_SEED ^ (data.length * 0x9E3779B185EBCA87L));
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        while (bb.remaining() >= 8) {
            long k = bb.getLong();
            h ^= mix64(k);
            h = Long.rotateLeft(h, 27) * 0x9E3779B185EBCA87L + 0x165667B19E3779F9L;
        }
        long k = 0;
        int rem = bb.remaining();
        for (int i = 0; i < rem; i++) {
            k ^= ((long) bb.get() & 0xFFL) << (8 * i);
        }
        h ^= mix64(k);
        h ^= h >>> 33; h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33; h *= 0xc4ceb9fe1a85ec53L;
        h ^= h >>> 33;
        return h;
    }
    public static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }


    /**
     * removes all instances of UUIDs for consistent hashing
     * @param input nondeterministic string with UUIDs
     * @return deterministic cleaned strings
     */
    public static String cleanString (String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String cleaned = input.replaceAll(" \\[[0-9a-f]+]", "");
        cleaned = cleaned.replaceAll("<[^>]*>", "");
        return cleaned;
    }


    public static UUID stringToUUID(String s) {
        long h = hash64(s);
        return new UUID(h, mix64(h));
    }
}
