// Test-only model: a chain of groups, to prove the server's read depth limit is above 5.
import { Namespace, Context } from "@ory/keto-namespace-types"

class User implements Namespace {}

class Group implements Namespace {
  related: {
    member: (User | SubjectSet<Group, "member">)[]
  }
}
