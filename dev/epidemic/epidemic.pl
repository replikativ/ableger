# The same outbreak in Perl, without a library: a question is a line of JSON, and so is its answer.
use strict; $| = 1;
sub perform { print $_[0], "\n"; my $l; select(undef, undef, undef, 0.02) while !defined($l = <STDIN>); $l =~ /"value":\s*([-+.eE\d]+)/ ? $1 : undef }
sub smaller { $_[0] < $_[1] ? $_[0] : $_[1] }
my @cases = (1, 3, 2, 6, 7, 13, 18, 27, 33, 39, 42, 35, 30, 21, 17, 10);
my $contagion = perform('["sample",["gamma",8.0,0.1],"contagion"]');
my $recovery = perform('["sample",["beta",4.0,8.0],"recovery"]');
my ($healthy, $ill) = (995, 5);
for my $t (0 .. $#cases) {
  my $new = smaller($healthy, perform(sprintf('["sample",["poisson",%.12g],"new%d"]', $contagion * $healthy * $ill / 1000 + 1e-9, $t)));
  my $well = smaller($ill, perform(sprintf('["sample",["poisson",%.12g],"well%d"]', $recovery * $ill + 1e-9, $t)));
  $healthy -= $new; $ill += $new - $well;
  perform(sprintf('["observe",["poisson",%.12g],%d,"seen%d"]', 0.4 * $new + 0.1, $cases[$t], $t));
}
printf "[\"return\",[%.12g,%.12g,%d]]\n", $contagion, $recovery, $ill;
<STDIN>;
