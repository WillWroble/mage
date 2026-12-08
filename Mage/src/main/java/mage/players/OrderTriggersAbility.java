package mage.players;

import mage.abilities.AbilityImpl;
import mage.constants.AbilityType;
import mage.constants.Zone;

import java.util.UUID;

/**
 * AI: fake ability to use as a flag for ordering triggers
 *
 * @author willwroble
 */
public class OrderTriggersAbility extends AbilityImpl {

    public OrderTriggersAbility() {
        super(AbilityType.SPECIAL_ACTION, Zone.ALL);
        this.usesStack = false;
        this.id = new  UUID(0, this.toString().hashCode());
    }

    protected OrderTriggersAbility(final OrderTriggersAbility ability) {
        super(ability);
    }

    @Override
    public OrderTriggersAbility copy() {
        return new OrderTriggersAbility(this);
    }

    @Override
    public String toString() {
        return "choose the next trigger to put on the stack";
    }

}
