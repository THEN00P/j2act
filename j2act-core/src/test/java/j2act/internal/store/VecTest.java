package j2act.internal.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** Vec against ArrayList, with forks each of which changes on its own. */
class VecTest {

  private static void step(Random random, List<Integer> a, List<Integer> b, int[] next) {
    int n = a.size();
    int op = random.nextInt(10);
    if (op < 3 || n == 0) {
      int at = random.nextInt(n + 1);
      a.add(at, next[0]);
      b.add(at, next[0]++);
    } else if (op < 5) {
      int at = random.nextInt(n);
      assertEquals(a.remove(at), b.remove(at));
    } else if (op < 6) {
      int at = random.nextInt(n);
      assertEquals(a.set(at, next[0]), b.set(at, next[0]++));
    } else if (op < 7) {
      int at = random.nextInt(n + 1);
      int count = random.nextInt(n - at + 1);
      a.subList(at, at + count).clear();
      b.subList(at, at + count).clear();
    } else if (op < 8) {
      int at = random.nextInt(n + 1);
      List<Integer> items = new ArrayList<>();
      for (int i = random.nextInt(40); i > 0; i--) {
        items.add(next[0]++);
      }
      a.addAll(at, items);
      b.addAll(at, items);
    } else if (op < 9) {
      // The chat's way: one at the end, the oldest but one gone.
      a.add(next[0]);
      b.add(next[0]++);
      if (a.size() > 2) {
        a.remove(1);
        b.remove(1);
      }
    } else if (n > 0) {
      int at = random.nextInt(n);
      assertEquals(a.get(at), b.get(at));
    }
  }

  @Test
  void isAListAndItsForksAreItsOwn() {
    for (int seed = 0; seed < 200; seed++) {
      Random random = new Random(seed);
      int[] next = {0};
      List<Integer> plain = new ArrayList<>();
      Vec<Integer> vec = new Vec<>();
      List<List<Integer>> plains = new ArrayList<>();
      List<Vec<Integer>> vecs = new ArrayList<>();
      for (int i = 0; i < 2000; i++) {
        step(random, plain, vec, next);
        if (random.nextInt(50) == 0) {
          // A fork: both go on on their own from here.
          plains.add(new ArrayList<>(plain));
          vecs.add(vec.fork());
        }
        if (!vecs.isEmpty() && random.nextInt(3) == 0) {
          int k = random.nextInt(vecs.size());
          step(random, plains.get(k), vecs.get(k), next);
        }
      }
      assertEquals(plain, vec, "seed " + seed);
      assertEquals(plain, new ArrayList<>(vec), "iterated, seed " + seed);
      for (int k = 0; k < vecs.size(); k++) {
        assertEquals(plains.get(k), vecs.get(k), "fork " + k + ", seed " + seed);
      }
      Vec<Integer> other = new Vec<>();
      other.become(vec);
      vec.add(-1);
      assertEquals(plain, other, "become, seed " + seed);
    }
  }
}
