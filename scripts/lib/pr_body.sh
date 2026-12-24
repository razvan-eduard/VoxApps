#!/bin/bash
# What a script writes into the body of a pull request that is not its own text. Sourced.

# vox_quote <file> <bytes> [end]
#
# The file as a Markdown code block, on stdout. The fence is longer than any run of backticks in the text,
# so no line of it ends the block. What does not fit in <bytes>, the two fences counted, is cut by whole
# lines: the end of the text, or with `end` its start. A note says so then. A line longer than a quarter of
# <bytes> is itself cut to that, with a mark. So one line and its fences fit, even one of backticks alone,
# and no quote of a text is empty.
#
# GitHub refuses a body of more than 65,536 characters. What one body quotes takes three quarters of that at
# most, and the last quarter is for the rest of it: a quarter for the files that a re-vendor adds and
# removes, and half for the patches that did not apply, or a quarter for the log of a build that failed.
# The last two never meet, since a tree with a patch that did not apply is not built.
vox_quote() {
    LC_ALL=C awk -v room="$2" -v keep="${3:-start}" '
        { line[NR] = $0 }
        END {
            fence = "```"
            for (i = 1; i <= NR; i++) {
                at = keep == "end" ? NR + 1 - i : i
                bytes = length(line[at])
                if (bytes > room / 4)
                    line[at] = substr(line[at], 1, int(room / 4)) " … (cut, the line has " bytes " bytes)"
                text = line[at]
                longer = fence
                for (rest = text; match(rest, /`+/); rest = substr(rest, RSTART + RLENGTH))
                    while (length(longer) <= RLENGTH) longer = longer "`"
                size += length(text) + 1
                if (size + 2 * length(longer) > room) break
                fence = longer
                count = i
            }
            first = keep == "end" ? NR - count + 1 : 1
            print fence
            for (i = first; i < first + count; i++) print line[i]
            print fence
            if (count == NR) exit
            if (keep == "end") printf "\nThe last %d of %d lines.", count, NR
            else printf "\nCut after %d of %d lines.", count, NR
            print " The log of the run has them all."
        }' "$1"
}
