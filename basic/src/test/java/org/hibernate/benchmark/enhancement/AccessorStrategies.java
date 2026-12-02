package org.hibernate.benchmark.enhancement;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.cfg.AccessorSettings;
import org.hibernate.cfg.AvailableSettings;
import org.hibernate.cfg.Configuration;

import jakarta.persistence.Entity;
import jakarta.persistence.Enumerated;
import jakarta.persistence.EnumType;
import jakarta.persistence.Id;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Benchmark comparing the {@code generated} (ByteBuddy) and {@code reflection} property
 * accessor strategies (see {@link AccessorSettings#ACCESSOR_STRATEGY}) under a workload
 * that is dominated by entity hydration, i.e. by {@code AccessOptimizer}/{@code PropertyAccess}
 * calls, rather than by SQL execution or instantiation.
 * <p>
 * Unlike {@link AccessOptimizers} -- which forces the use of the reflection optimizer by
 * swapping out the {@code BytecodeProvider} entirely -- this benchmark exercises the
 * strategy switch that end users would actually configure via
 * {@link AccessorSettings#ACCESSOR_STRATEGY}.
 * <p>
 * To make the effect visible outside of normal JVM caches/interning we use a single, wide
 * entity (19 persistent attributes) and a large, realistic-looking row count (tens of
 * thousands), with numeric identifiers/values well outside the ranges cached by
 * {@link Integer#valueOf(int)}/{@link Long#valueOf(long)}.
 */
@State(Scope.Thread)
public class AccessorStrategies {

	public enum Strategy {
		GENERATED( "generated" ),
		REFLECTION( "reflection" );

		private final String configValue;

		Strategy(String configValue) {
			this.configValue = configValue;
		}
	}

	@Param
	private Strategy strategy;

	// Deliberately large: we want the full accessor cost to show up outside of
	// a handful of JIT-inlined calls, and well outside typical small-collection sizes.
	@Param({ "48217" })
	private int count;

	private SessionFactory sessionFactory;
	private Session session;

	@Setup
	public void setup() {
		sessionFactory = buildSessionFactory( strategy );
		populateData( sessionFactory, count );
		session = sessionFactory.openSession();
		session.getTransaction().begin();
	}

	@TearDown
	public void destroy() {
		session.getTransaction().commit();
		session.close();
		sessionFactory.close();
	}

	@Benchmark
	public long query(Blackhole bh) {
		final List<Customer> results = session.createQuery( "from Customer", Customer.class ).getResultList();
		long acc = 0;
		for ( Customer customer : results ) {
			// Touch every attribute so that both the hydration (setPropertyValues) and
			// plain getter paths are included -- the former is where the accessor
			// strategy difference actually shows up.
			acc += customer.getId();
			acc += customer.getAccountNumber();
			acc += customer.getLoyaltyPoints();
			acc += customer.getRiskScore();
			acc += Double.doubleToLongBits( customer.getBalance() );
			acc += Double.doubleToLongBits( customer.getCreditLimit() );
			acc += customer.isActive() ? 1 : 0;
			acc += customer.getTier().ordinal();
			bh.consume( customer.getExternalId() );
			bh.consume( customer.getFirstName() );
			bh.consume( customer.getLastName() );
			bh.consume( customer.getEmail() );
			bh.consume( customer.getPhoneNumber() );
			bh.consume( customer.getAddressLine1() );
			bh.consume( customer.getAddressLine2() );
			bh.consume( customer.getCity() );
			bh.consume( customer.getState() );
			bh.consume( customer.getPostalCode() );
			bh.consume( customer.getCountry() );
			bh.consume( customer.getCreatedAt() );
		}
		assert results.size() == count;
		session.clear();
		return acc;
	}

	private static SessionFactory buildSessionFactory(Strategy strategy) {
		final Configuration config = new Configuration();
		config.addAnnotatedClass( Customer.class );
		final StandardServiceRegistryBuilder srb = config.getStandardServiceRegistryBuilder();
		srb.applySetting( AvailableSettings.SHOW_SQL, false )
				.applySetting( AvailableSettings.DIALECT, "org.hibernate.dialect.H2Dialect" )
				.applySetting( AvailableSettings.JAKARTA_JDBC_DRIVER, "org.h2.Driver" )
				.applySetting( AvailableSettings.JAKARTA_JDBC_URL, "jdbc:h2:mem:accessor_strategies;DB_CLOSE_DELAY=-1" )
				.applySetting( AvailableSettings.JAKARTA_JDBC_USER, "sa" )
				.applySetting( AvailableSettings.HBM2DDL_AUTO, "create-drop" )
				.applySetting( AvailableSettings.STATEMENT_BATCH_SIZE, "50" )
				.applySetting( AccessorSettings.ACCESSOR_STRATEGY, strategy.configValue );
		return config.buildSessionFactory( srb.build() );
	}

	private static void populateData(SessionFactory sf, int count) {
		final Session session = sf.openSession();
		session.getTransaction().begin();
		for ( int i = 0; i < count; i++ ) {
			session.persist( randomCustomer( i ) );
			if ( i % 500 == 0 ) {
				session.flush();
				session.clear();
			}
		}
		session.getTransaction().commit();
		session.close();
	}

	private static final String[] FIRST_NAMES = {
			"Alexandra", "Benjamin", "Charlotte", "Dimitri", "Esperanza", "Fabian", "Giselle",
			"Hiroshi", "Isabela", "Jovan", "Katarzyna", "Leopold", "Mireille", "Marek"
	};
	private static final String[] LAST_NAMES = {
			"Okonkwo", "Papadopoulos", "Reinholt", "Goldmann", "Takahashi", "Valenzuela",
			"Winterbourne", "Yamamoto", "Zabrowski", "Delacroix", "Fitzgerald", "Gunnarsson"
	};
	private static final String[] CITIES = {
			"Ljubljana", "Reykjavik", "Porto Alegre", "Warsaw", "Addis Ababa",
			"Christchurch", "Thessaloniki", "Guadalajara", "Bratislava", "Nairobi"
	};
	private static final String[] COUNTRIES = {
			"Slovenia", "Iceland", "Brazil", "Italy", "Ethiopia", "New Zealand",
			"Greece", "Ukraine", "Mexico", "Slovakia", "Kenya", "Poland"
	};

	private static Customer randomCustomer(int i) {
		// Offsets chosen to stay well outside the Integer/Long valueOf caches
		// (-128..127) and to avoid repetitive/round looking data.
		final long id = 700_104_233L + i * 7L;
		final long accountNumber = 9_053_612_441L + i * 31L;
		final String firstName = FIRST_NAMES[i % FIRST_NAMES.length];
		final String lastName = LAST_NAMES[(i / FIRST_NAMES.length) % LAST_NAMES.length];
		final String city = CITIES[i % CITIES.length];
		final String country = COUNTRIES[i % COUNTRIES.length];

		final Customer customer = new Customer();
		customer.setId( id );
		customer.setExternalId( "CUS-" + Long.toString( id, 36 ).toUpperCase() + "-" + i );
		customer.setAccountNumber( accountNumber );
		customer.setFirstName( firstName );
		customer.setLastName( lastName );
		customer.setEmail( firstName.toLowerCase() + "." + lastName.toLowerCase() + i + "@example.com" );
		customer.setPhoneNumber( "+1-" + ( 2_010_000_000L + i * 13L % 9_000_000L ) );
		customer.setAddressLine1( ( 100 + i % 8899 ) + " " + lastName + " Boulevard" );
		customer.setAddressLine2( "Suite " + ( 1 + i % 4312 ) );
		customer.setCity( city );
		customer.setState( "Region-" + ( i % 57 ) );
		customer.setPostalCode( String.format( "%05d", ( 10_091 + i * 37 ) % 99_999 ) );
		customer.setCountry( country );
		customer.setBalance( 128.37 + ( i % 97_531 ) * 1.1137 );
		customer.setCreditLimit( 5_432.19 + ( i % 48_113 ) * 2.718 );
		customer.setLoyaltyPoints( 128_000 + i * 17 % 913_000 );
		customer.setRiskScore( 1_280 + i * 3 % 8_192 );
		customer.setActive( i % 11 != 0 );
		customer.setTier( Customer.Tier.values()[i % Customer.Tier.values().length] );
		customer.setCreatedAt( Instant.parse( "2016-04-11T08:23:17Z" ).plus( i * 97L, ChronoUnit.MINUTES ) );
		return customer;
	}

	@Entity(name = "Customer")
	static class Customer {
		private Long id;
		private String externalId;
		private long accountNumber;
		private String firstName;
		private String lastName;
		private String email;
		private String phoneNumber;
		private String addressLine1;
		private String addressLine2;
		private String city;
		private String state;
		private String postalCode;
		private String country;
		private double balance;
		private double creditLimit;
		private int loyaltyPoints;
		private int riskScore;
		private boolean active;
		private Tier tier;
		private Instant createdAt;

		enum Tier {
			BRONZE, SILVER, GOLD, PLATINUM
		}

		@Id
		public Long getId() {
			return id;
		}

		public void setId(Long id) {
			this.id = id;
		}

		public String getExternalId() {
			return externalId;
		}

		public void setExternalId(String externalId) {
			this.externalId = externalId;
		}

		public long getAccountNumber() {
			return accountNumber;
		}

		public void setAccountNumber(long accountNumber) {
			this.accountNumber = accountNumber;
		}

		public String getFirstName() {
			return firstName;
		}

		public void setFirstName(String firstName) {
			this.firstName = firstName;
		}

		public String getLastName() {
			return lastName;
		}

		public void setLastName(String lastName) {
			this.lastName = lastName;
		}

		public String getEmail() {
			return email;
		}

		public void setEmail(String email) {
			this.email = email;
		}

		public String getPhoneNumber() {
			return phoneNumber;
		}

		public void setPhoneNumber(String phoneNumber) {
			this.phoneNumber = phoneNumber;
		}

		public String getAddressLine1() {
			return addressLine1;
		}

		public void setAddressLine1(String addressLine1) {
			this.addressLine1 = addressLine1;
		}

		public String getAddressLine2() {
			return addressLine2;
		}

		public void setAddressLine2(String addressLine2) {
			this.addressLine2 = addressLine2;
		}

		public String getCity() {
			return city;
		}

		public void setCity(String city) {
			this.city = city;
		}

		public String getState() {
			return state;
		}

		public void setState(String state) {
			this.state = state;
		}

		public String getPostalCode() {
			return postalCode;
		}

		public void setPostalCode(String postalCode) {
			this.postalCode = postalCode;
		}

		public String getCountry() {
			return country;
		}

		public void setCountry(String country) {
			this.country = country;
		}

		public double getBalance() {
			return balance;
		}

		public void setBalance(double balance) {
			this.balance = balance;
		}

		public double getCreditLimit() {
			return creditLimit;
		}

		public void setCreditLimit(double creditLimit) {
			this.creditLimit = creditLimit;
		}

		public int getLoyaltyPoints() {
			return loyaltyPoints;
		}

		public void setLoyaltyPoints(int loyaltyPoints) {
			this.loyaltyPoints = loyaltyPoints;
		}

		public int getRiskScore() {
			return riskScore;
		}

		public void setRiskScore(int riskScore) {
			this.riskScore = riskScore;
		}

		public boolean isActive() {
			return active;
		}

		public void setActive(boolean active) {
			this.active = active;
		}

		@Enumerated(EnumType.STRING)
		public Tier getTier() {
			return tier;
		}

		public void setTier(Tier tier) {
			this.tier = tier;
		}

		public Instant getCreatedAt() {
			return createdAt;
		}

		public void setCreatedAt(Instant createdAt) {
			this.createdAt = createdAt;
		}
	}

	public static void main(String[] args) {
		final AccessorStrategies benchmark = new AccessorStrategies();
		benchmark.strategy = Strategy.GENERATED;
		benchmark.count = 1_000;

		benchmark.setup();
		benchmark.query( null );
		benchmark.destroy();
	}
}
