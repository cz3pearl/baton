package me.mzj.baton.concept;

public sealed interface SubmittedElement permits DescribedElement, SubmittedLink {

    ElementKey key();

    String name();
}
