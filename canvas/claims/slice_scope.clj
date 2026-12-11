(ns canvas.claims.slice-scope
  "The claims the slice-scope design commits nido to: a site a drain's coordinator takes off a slice
   as residue stops being that slice's, in the one reading of a slice's scope, so neither its brief
   nor its review's yardstick asks it of the slice again and a carved misfit cannot hold the slice
   unlandable.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drain :refer [slice-brief!]]
            [canvas.coordinator.record.drain :refer [sites-held]]
            [canvas.review.passes :refer [discover-design-record]]))

(Claim residue-a-slice-left-is-not-its-scope
  "sites-held answers a plan's sites, in its order, less exactly the sites of the residue items the given slice left — carved from its misfit or named at its clearance, whatever their disposition; residue another slice left, or an item naming only part of a site, takes no site off."
  {:evidence "test" :reads [sites-held] :kind "guarantee" :source "judged"})

(Claim a-slice-is-judged-on-the-sites-it-holds
  "For a drain slice, discover-design-record's shape lists as the slice's sites exactly what sites-held answers for its plan, and names each site taken off it as one no step, ready gate or standing order asks of that slice; its invariants stay the recipe's steps, ready gates and standing orders verbatim."
  {:evidence "test" :reads [discover-design-record sites-held] :kind "guarantee" :source "judged"})

(Claim a-slice-is-briefed-on-the-sites-it-holds
  "slice-brief! lists as the slice's sites exactly what sites-held answers for its plan, and names the sites taken off it as not the slice's."
  {:evidence "test" :reads [slice-brief! sites-held] :kind "guarantee" :source "judged"})
