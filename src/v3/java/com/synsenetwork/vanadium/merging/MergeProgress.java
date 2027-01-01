package com.synsenetwork.vanadium.merging;

/**
 * How many searches and merges of a level got how far since it started. The numbers are read one after the other, so
 * they needn't add up while items merge.
 *
 * @param submitted searches that were given to a turn
 * @param answered  of those, how many a turn is done with, on a worker; also with nothing found
 * @param decided   merges that turns have published
 * @param retried   attempts of turns that came to nothing because somebody else had changed one of the items
 * @param landed    merges that the live items went through
 * @param absorbed  items that are gone because another has what they had
 * @param refused   merges that were published but not done, because one of the live items had changed
 */
public record MergeProgress(long submitted, long answered, long decided, long retried, long landed, long absorbed,
                            long refused) {
}
