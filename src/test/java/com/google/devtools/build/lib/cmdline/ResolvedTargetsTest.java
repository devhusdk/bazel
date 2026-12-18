// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.google.devtools.build.lib.cmdline;

import static com.google.common.truth.Truth.assertThat;

import com.google.common.base.Predicates;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ResolvedTargets}. */
@RunWith(JUnit4.class)
public class ResolvedTargetsTest {

  private static ImmutableSet<Integer> range(int from, int to) {
    return IntStream.range(from, to).boxed().collect(ImmutableSet.toImmutableSet());
  }

  private static ResolvedTargets<Integer> positive(ImmutableSet<Integer> targets) {
    return new ResolvedTargets<>(targets, false);
  }

  /** Applies each negative with its own {@code filter}, the way callers did before. */
  private static ResolvedTargets.Builder<Integer> filterEach(
      ResolvedTargets.Builder<Integer> builder, List<ImmutableSet<Integer>> negatives) {
    for (ImmutableSet<Integer> negative : negatives) {
      builder.filter(Predicates.not(Predicates.in(negative)));
    }
    return builder;
  }

  private static void assertSameResult(
      ResolvedTargets<Integer> actual, ResolvedTargets<Integer> expected) {
    assertThat(actual.getTargets()).containsExactlyElementsIn(expected.getTargets()).inOrder();
    assertThat(actual.getFilteredTargets())
        .containsExactlyElementsIn(expected.getFilteredTargets())
        .inOrder();
    assertThat(actual.hasError()).isEqualTo(expected.hasError());
  }

  @Test
  public void filterOutAll_manySingleTargetNegatives_keepsOnlyUnlistedTargets() {
    ImmutableSet<Integer> all = range(0, 5_000);
    List<ImmutableSet<Integer>> negatives = new ArrayList<>();
    for (int target : all) {
      if (target % 100 != 0) {
        negatives.add(ImmutableSet.of(target));
      }
    }

    ResolvedTargets<Integer> result =
        ResolvedTargets.<Integer>builder().merge(positive(all)).filterOutAll(negatives).build();

    assertThat(result.getTargets())
        .containsExactlyElementsIn(
            all.stream()
                .filter(target -> target % 100 == 0)
                .collect(ImmutableList.toImmutableList()))
        .inOrder();
    assertSameResult(
        result,
        filterEach(ResolvedTargets.<Integer>builder().merge(positive(all)), negatives).build());
  }

  @Test
  public void filterOutAll_filteredTargetsFollowTheFirstNegativeThatListsThem() {
    ImmutableList<ImmutableSet<Integer>> negatives =
        ImmutableList.of(ImmutableSet.of(4, 1), ImmutableSet.of(3, 1, 9), ImmutableSet.of(0));

    ResolvedTargets<Integer> result =
        ResolvedTargets.<Integer>builder()
            .merge(positive(range(0, 6)))
            .filterOutAll(negatives)
            .build();

    assertThat(result.getTargets()).containsExactly(2, 5).inOrder();
    assertThat(result.getFilteredTargets()).containsExactly(1, 4, 3, 0).inOrder();
  }

  @Test
  public void filterOutAll_noNegatives_changesNothing() {
    ResolvedTargets<Integer> result =
        ResolvedTargets.<Integer>builder()
            .merge(positive(range(0, 3)))
            .filterOutAll(ImmutableList.of())
            .build();

    assertThat(result.getTargets()).containsExactly(0, 1, 2).inOrder();
    assertThat(result.getFilteredTargets()).isEmpty();
  }

  @Test
  public void filterOutAll_mixedPositiveAndNegativeRuns_matchesOneFilterPerNegative() {
    Random random = new Random(20261218L);
    for (int round = 0; round < 200; round++) {
      ResolvedTargets.Builder<Integer> batched = ResolvedTargets.builder();
      ResolvedTargets.Builder<Integer> sequential = ResolvedTargets.builder();
      List<ImmutableSet<Integer>> run = new ArrayList<>();
      int patterns = 1 + random.nextInt(30);
      for (int pattern = 0; pattern < patterns; pattern++) {
        ImmutableSet<Integer> targets = randomTargets(random);
        if (random.nextInt(3) == 0) {
          batched.filterOutAll(run);
          filterEach(sequential, run);
          run.clear();
          ResolvedTargets<Integer> expansion =
              new ResolvedTargets<>(targets, randomTargets(random), random.nextInt(10) == 0);
          batched.merge(expansion);
          sequential.merge(expansion);
        } else {
          run.add(targets);
        }
      }
      batched.filterOutAll(run);
      filterEach(sequential, run);

      assertSameResult(batched.build(), sequential.build());
    }
  }

  private static ImmutableSet<Integer> randomTargets(Random random) {
    ImmutableSet.Builder<Integer> targets = ImmutableSet.builder();
    int size = random.nextInt(12);
    for (int i = 0; i < size; i++) {
      targets.add(random.nextInt(40));
    }
    return targets.build();
  }
}
