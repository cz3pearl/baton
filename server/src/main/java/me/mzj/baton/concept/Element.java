package me.mzj.baton.concept;

public sealed interface Element permits DescribedElement, LinkedElement {

    ElementKey key();

    String name();
}
