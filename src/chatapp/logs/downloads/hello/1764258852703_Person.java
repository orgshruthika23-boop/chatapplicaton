class Person
{
	private String firstName;
	private String lastName;
	private char gender;
	public Person(){
		firstName=" ";
		lastName=" ";
		gender=' ';
	}
	public Person(String firstName,String lastName,char gender){
		this.firstName=firstName;
		this.lastName=lastName;
		this.gender=gender;
	}
	public String getFirstName(){
		return firstName;
	}
	public String getLastName(){
		return lastName;
	}
	public char getGender(){
		return gender;
	}
	public void setFirstName(String firstName){
		this.firstName=firstName;
	}
	public void setLastName(String lastName){
		this.lastName=lastName;
	}
	public void setGender(char gender){
		this.gender=gender;
	}
	public String toString(){
		return "First Name:"+firstName+"Last Name:"+lastName+"Gender:"+gender;
	}
}
