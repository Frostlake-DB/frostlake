/*
 * Copyright 2026 MLorek
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.frostlake.executor.expressions;

/**
 * What a comparison's node settles for every row it is evaluated for, read once: the collation it compares two
 * texts under, whether either side is a UUID, whether a side is read as its value stands beside the other side's
 * type, whether a side is a DECFLOAT - which an arithmetic operation's node settles too - and that its two
 * operands were judged as constants. Each is asked of the node and of the static types of its operands, never of
 * a row, and was worked out or looked up again for every row.
 *
 * <p>A fact is recorded where the row's evaluation first reaches the question and only once it was answered: a
 * comparison refused there - two collations that disagree - is refused for every row that reaches it, as before.
 * The visitor that holds the facts drops them when the relations its references resolve in change (see
 * {@code ExpressionEvaluatorVisitor#forgetNodeFacts}), and neither records nor reads them inside a lambda's body,
 * whose parameters are typed by each call.
 */
final class ComparisonFacts {

    private boolean constantsJudged;
    private boolean collationSettled;
    private CollationSpec collation;
    private boolean uuidSettled;
    private boolean readsUuid;
    private boolean decfloatSettled;
    private boolean decfloat;
    private boolean leftAsRead;
    private boolean rightAsRead;
    private boolean directJudged;
    private boolean direct;
    private SettledColumnRead leftRead;
    private SettledColumnRead rightRead;
    private boolean leftLiteral;
    private boolean rightLiteral;
    private Object leftValue;
    private Object rightValue;

    /**
     * Whether the operands are still to be judged as constants: true for the first asking, false after it.
     *
     * @return whether this is the first asking
     */
    boolean judgesConstants() {
        if (constantsJudged) {
            return false;
        }
        constantsJudged = true;
        return true;
    }

    /** @return whether the collation two texts are compared under is settled */
    boolean collationSettled() {
        return collationSettled;
    }

    /** @return the settled collation's rules, or null for a binary comparison */
    CollationSpec collation() {
        return collation;
    }

    /**
     * Settles the collation two texts are compared under.
     *
     * @param rules its rules, or null for a binary comparison
     */
    void settleCollation(final CollationSpec rules) {
        collation = rules;
        collationSettled = true;
    }

    /** @return whether it is settled whether either side is a UUID */
    boolean uuidSettled() {
        return uuidSettled;
    }

    /** @return whether either side is a UUID, once settled */
    boolean readsUuid() {
        return readsUuid;
    }

    /**
     * Settles whether either side is a UUID.
     *
     * @param either whether one is
     */
    void settleUuid(final boolean either) {
        readsUuid = either;
        uuidSettled = true;
    }

    /** Whether {@link #isDecfloat} was settled. */
    boolean decfloatSettled() {
        return decfloatSettled;
    }

    /** Whether a side of the operation is a DECFLOAT, so that it is computed as one. */
    boolean isDecfloat() {
        return decfloat;
    }

    /** Settles whether a side of the operation is a DECFLOAT. */
    void settleDecfloat(final boolean either) {
        decfloat = either;
        decfloatSettled = true;
    }

    /**
     * Whether a side's value is compared as it was read: the side is no VARIANT and nothing of the other side's
     * type converts it.
     *
     * @param onLeft the left side, or the right
     * @return whether that is settled so
     */
    boolean asRead(final boolean onLeft) {
        return onLeft ? leftAsRead : rightAsRead;
    }

    /**
     * Settles that a side's value is compared as it was read.
     *
     * @param onLeft the left side, or the right
     */
    void settleAsRead(final boolean onLeft) {
        if (onLeft) {
            leftAsRead = true;
        } else {
            rightAsRead = true;
        }
    }

    /** @return whether {@link #isDirect} was judged */
    boolean directJudged() {
        return directJudged;
    }

    /**
     * Whether the comparison's node is one whose two values are compared as they are read: no operand a subquery,
     * no side a DECFLOAT, and each side read as its value stands. What a row's two values can still ask for - a
     * text beside a number, a collation, a UUID - is asked of the values where they are compared.
     *
     * @return whether the values are compared as read
     */
    boolean isDirect() {
        return direct;
    }

    /**
     * Judges {@link #isDirect}, once.
     *
     * @param asRead whether the comparison's values are compared as read
     */
    void judgeDirect(final boolean asRead) {
        direct = asRead;
        directJudged = true;
    }

    /** @return where an operand that is a column reference reads its value, or null where that is not settled */
    SettledColumnRead read(final boolean onLeft) {
        return onLeft ? leftRead : rightRead;
    }

    /** Settles where an operand that is a column reference reads its value. */
    void settleRead(final boolean onLeft, final SettledColumnRead where) {
        if (onLeft) {
            leftRead = where;
        } else {
            rightRead = where;
        }
    }

    /** @return whether an operand is a literal, whose value {@link #literalValue} answers */
    boolean isLiteral(final boolean onLeft) {
        return onLeft ? leftLiteral : rightLiteral;
    }

    /** @return the value of an operand that is a literal */
    Object literalValue(final boolean onLeft) {
        return onLeft ? leftValue : rightValue;
    }

    /** Settles an operand as a literal of a value. */
    void settleLiteral(final boolean onLeft, final Object value) {
        if (onLeft) {
            leftLiteral = true;
            leftValue = value;
        } else {
            rightLiteral = true;
            rightValue = value;
        }
    }
}
