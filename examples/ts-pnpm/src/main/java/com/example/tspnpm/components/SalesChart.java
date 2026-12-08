package com.example.tspnpm.components;

import static j2act.Reactive.*;
import static j2act.html.TagCreator.*;

import java.util.ArrayList;
import java.util.List;

import j2act.View;
import j2act.Client;
import j2act.ComponentTag;
import j2act.DomContent;
import j2act.Mount;
import j2act.Signal;
import j2act.html.tags.DivTag;

/**
 * Chart.js from npm in a TypeScript client module (SalesChart.client.ts), styled by a CSS
 * module, with a server-rendered legend inside the chart's box as a slot.
 */
public final class SalesChart extends ComponentTag<SalesChart> {
  private Signal<List<Integer>> sales;


  /** A bar chart of monthly sales. */
  interface Bars extends Client {
    Mount<DivTag> mount(List<String> months, List<Integer> sales, DomContent legend);
  }

  private static final List<String> MONTHS = List.of("Jan", "Feb", "Mar", "Apr", "May", "Jun");

  public static SalesChart salesChart() {
    return new SalesChart();
  }

  @Override protected View setup() {
    var bars = createClient(Bars.class);
    sales = createSignal(List.of(10, 20, 30));
    return () -> {
    List<Integer> values = sales.get();
    return div(
      div()
        .withId("sales")
        .withClient(bars.mount(MONTHS.subList(0, values.size()), values, legend(values))),
      button("Add a month")
        .withId("sales-add")
        .withCondDisabled(values.size() >= MONTHS.size())
        .onClick(e -> {
          List<Integer> next = new ArrayList<>(sales.get());
          next.add(5 * next.size());
          sales.set(next);
        })
    );
    };
  }

  private DivTag legend(List<Integer> values) {
    int total = values.stream().mapToInt(Integer::intValue).sum();
    return div(
      span("total " + total)
        .withClass("sales-total"),
      button("Bump " + MONTHS.get(values.size() - 1))
        .withClass("sales-bump")
        .onClick(e -> {
          List<Integer> next = new ArrayList<>(sales.get());
          next.set(next.size() - 1, next.get(next.size() - 1) + 10);
          sales.set(next);
        })
    ).withClass("sales-legend");
  }
}
