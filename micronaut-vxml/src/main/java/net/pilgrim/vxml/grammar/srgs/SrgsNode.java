package net.pilgrim.vxml.grammar.srgs;

import java.io.Serializable;

/**
 * Common interface for all AST nodes within a Speech Recognition Grammar Specification (SRGS) grammar.
 */
public sealed interface SrgsNode extends Serializable permits SrgsItem, SrgsTag, SrgsRuleRef, SrgsToken, SrgsOneOf, SrgsSequence {
}
